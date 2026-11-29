import crypto from 'node:crypto';
// ------------------------------------------------------------------ base64url
/** Buffer → base64url（无填充）。WebAuthn 全流程都用这个变体。 */
export function toB64Url(buf) {
    return buf.toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
/** base64url → Buffer；容忍带 '-'/'_' 与缺失填充，非法输入抛异常。 */
export function fromB64Url(text) {
    const raw = String(text || '').trim();
    if (!raw)
        return Buffer.alloc(0);
    const s = raw.replace(/-/g, '+').replace(/_/g, '/');
    const pad = s.length % 4 === 0 ? '' : '='.repeat(4 - (s.length % 4));
    return Buffer.from(s + pad, 'base64');
}
/**
 * 最小 CBOR 解码器（RFC 8949 的一个子集）。
 *
 * 只处理 definite-length 编码；indefinite-length（0x1f 起始）在 WebAuthn 结构里不会出现，
 * 真遇到就抛错而不是猜。tag(6) 直接透传其内部值（attestation 里偶见，不影响取值）。
 */
export function cborDecode(buf, offset = 0) {
    if (offset >= buf.length)
        throw new Error('CBOR 数据不完整');
    const first = buf[offset];
    const major = first >> 5;
    const info = first & 0x1f;
    let cursor = offset + 1;
    let len = info;
    if (info === 24) {
        if (cursor + 1 > buf.length)
            throw new Error('CBOR 长度字节不完整');
        len = buf[cursor];
        cursor += 1;
    }
    else if (info === 25) {
        if (cursor + 2 > buf.length)
            throw new Error('CBOR 长度字节不完整');
        len = buf.readUInt16BE(cursor);
        cursor += 2;
    }
    else if (info === 26) {
        if (cursor + 4 > buf.length)
            throw new Error('CBOR 长度字节不完整');
        len = buf.readUInt32BE(cursor);
        cursor += 4;
    }
    else if (info === 27) {
        if (cursor + 8 > buf.length)
            throw new Error('CBOR 长度字节不完整');
        const big = buf.readBigUInt64BE(cursor);
        cursor += 8;
        if (major === 7) {
            // double
            return { value: Number(buf.readDoubleBE(cursor - 8)), offset: cursor };
        }
        // 超过 2^53 的值在 WebAuthn 里用不到，保守转 number
        return { value: Number(big), offset: cursor };
    }
    else if (info === 31) {
        throw new Error('不支持 indefinite-length CBOR');
    }
    switch (major) {
        case 0:
            return { value: len, offset: cursor };
        case 1:
            return { value: -1 - len, offset: cursor };
        case 2: {
            if (cursor + len > buf.length)
                throw new Error('CBOR 字节串越界');
            return { value: buf.subarray(cursor, cursor + len), offset: cursor + len };
        }
        case 3: {
            if (cursor + len > buf.length)
                throw new Error('CBOR 文本越界');
            return { value: buf.subarray(cursor, cursor + len).toString('utf8'), offset: cursor + len };
        }
        case 4: {
            const arr = [];
            for (let i = 0; i < len; i++) {
                const r = cborDecode(buf, cursor);
                arr.push(r.value);
                cursor = r.offset;
            }
            return { value: arr, offset: cursor };
        }
        case 5: {
            const map = new Map();
            for (let i = 0; i < len; i++) {
                const k = cborDecode(buf, cursor);
                cursor = k.offset;
                const v = cborDecode(buf, cursor);
                cursor = v.offset;
                const key = typeof k.value === 'bigint' ? Number(k.value) : k.value;
                map.set(key, v.value);
            }
            return { value: map, offset: cursor };
        }
        case 6: {
            // tag：忽略标记本身，返回其内部值
            const inner = cborDecode(buf, cursor);
            return { value: inner.value, offset: inner.offset };
        }
        default: {
            // major 7：简单值
            if (info === 20)
                return { value: false, offset: cursor };
            if (info === 21)
                return { value: true, offset: cursor };
            if (info === 22)
                return { value: null, offset: cursor };
            if (info === 25) {
                // half float（WebAuthn 不用，但别崩）
                const raw = buf.readUInt16BE(cursor - 2);
                const sign = raw >> 15 ? -1 : 1;
                const exp = (raw >> 10) & 0x1f;
                const frac = raw & 0x3ff;
                const v = exp === 0 ? sign * frac * Math.pow(2, -24) : sign * (1 + frac / 1024) * Math.pow(2, exp - 15);
                return { value: v, offset: cursor };
            }
            return { value: null, offset: cursor };
        }
    }
}
function mapBytes(map, key) {
    const v = map.get(key);
    return Buffer.isBuffer(v) ? v : null;
}
function mapNum(map, key) {
    const v = map.get(key);
    if (typeof v === 'number')
        return v;
    if (typeof v === 'bigint')
        return Number(v);
    return null;
}
/**
 * COSE 公钥（RFC 8152）→ 标准 JWK。
 *
 * - EC2（kty=2，crv=1 即 P-256）：只支持 P-256；其它曲线（P-384/P-521）在 Passkey 里极罕见，
 *   若遇到宁可明确报错也不要静默降级成「验签必失败」。
 * - RSA（kty=3）：n/e 直接搬成 JWK 的 n/e。
 * - OKP（kty=1，crv=6 即 Ed25519）：x 搬成 JWK 的 x。
 */
export function coseToJwk(raw) {
    const parsed = cborDecode(raw);
    const map = parsed.value;
    if (!(map instanceof Map))
        throw new Error('COSE 公钥不是 CBOR map');
    const kty = mapNum(map, 1);
    const alg = mapNum(map, 3);
    if (kty === null || alg === null)
        throw new Error('COSE 公钥缺少 kty/alg');
    if (kty === 2) {
        const crv = mapNum(map, -1);
        const x = mapBytes(map, -2);
        const y = mapBytes(map, -3);
        if (crv !== 1)
            throw new Error('不支持的 EC 曲线（仅支持 P-256）');
        if (!x || !y)
            throw new Error('COSE 公钥缺少 x/y');
        return { jwk: { kty: 'EC', crv: 'P-256', x: toB64Url(x), y: toB64Url(y) }, alg };
    }
    if (kty === 3) {
        const n = mapBytes(map, -1);
        const e = mapBytes(map, -2);
        if (!n || !e)
            throw new Error('COSE 公钥缺少 n/e');
        return { jwk: { kty: 'RSA', n: toB64Url(n), e: toB64Url(e) }, alg };
    }
    if (kty === 1) {
        const crv = mapNum(map, -1);
        const x = mapBytes(map, -2);
        if (crv !== 6)
            throw new Error('不支持的 OKP 曲线（仅支持 Ed25519）');
        if (!x)
            throw new Error('COSE 公钥缺少 x');
        return { jwk: { kty: 'OKP', crv: 'Ed25519', x: toB64Url(x) }, alg };
    }
    throw new Error('不支持的 COSE 密钥类型 kty=' + kty);
}
/** 解析 authenticatorData（注册与断言共用）。 */
export function parseAuthData(buf) {
    if (buf.length < 37)
        throw new Error('authenticatorData 长度不足');
    const rpIdHash = buf.subarray(0, 32);
    const flags = buf[32];
    const counter = buf.readUInt32BE(33);
    const out = {
        rpIdHash,
        flags,
        counter,
        userPresent: (flags & 0x01) !== 0,
        userVerified: (flags & 0x04) !== 0,
    };
    const hasAttested = (flags & 0x40) !== 0;
    if (hasAttested) {
        if (buf.length < 37 + 18)
            throw new Error('authenticatorData 缺少 attestedCredentialData');
        out.aaguid = buf.subarray(37, 53);
        const idLen = buf.readUInt16BE(53);
        const idStart = 55;
        if (buf.length < idStart + idLen)
            throw new Error('authenticatorData 凭据 id 越界');
        out.credentialId = buf.subarray(idStart, idStart + idLen);
        out.coseKey = buf.subarray(idStart + idLen);
    }
    return out;
}
function parseClientData(b64) {
    const text = fromB64Url(b64).toString('utf8');
    let raw;
    try {
        raw = JSON.parse(text);
    }
    catch {
        throw new Error('clientDataJSON 不是合法 JSON');
    }
    const obj = raw;
    return {
        type: typeof obj.type === 'string' ? obj.type : '',
        challenge: typeof obj.challenge === 'string' ? obj.challenge : '',
        origin: typeof obj.origin === 'string' ? obj.origin : '',
    };
}
/**
 * origin 归一化：小写、去尾部斜杠。
 *
 * 额外把回环地址的两个写法视同（`127.0.0.1:7800` 与 `localhost:7800`）——二者都是本机安全上下文，
 * 浏览器注册时用哪个由用户输入的地址决定，服务端不该因为写法不同而拒绝。
 */
export function normalizeOrigin(s) {
    return s.trim().toLowerCase().replace(/\/+$/, '').replace(/^http:\/\/localhost(?=[:/]|$)/, 'http://127.0.0.1')
        .replace(/^https:\/\/localhost(?=[:/]|$)/, 'https://127.0.0.1');
}
/** origin 比较：允许调用方给多个等价候选（http 与 https、localhost 与 127.0.0.1）。 */
export function sameOrigin(a, b) {
    if (!a)
        return false;
    const list = Array.isArray(b) ? b : [b];
    const target = normalizeOrigin(a);
    return list.some((item) => !!item && normalizeOrigin(item) === target);
}
/** challenge 比较：统一按 base64url 解码后的字节比，避免填充/大小写变体导致误判。 */
function sameChallenge(a, b) {
    try {
        const x = fromB64Url(a);
        const y = fromB64Url(b);
        return x.length > 0 && x.length === y.length && crypto.timingSafeEqual(x, y);
    }
    catch {
        return false;
    }
}
/**
 * 校验注册（navigator.credentials.create 的结果）。
 *
 * 只信任 authData 里的 COSE 公钥与 credentialId：attestationObject 的 attStmt 不验签，
 * 因此 `fmt` 无论 none/packed/tpm 都接受；但 rpIdHash / challenge / origin /
 * UP(User Present) 必须严格匹配，否则一个被替换的响应就能塞进任意公钥。
 */
export function verifyRegistration(input) {
    try {
        const clientData = parseClientData(input.clientDataJSON);
        if (clientData.type !== 'webauthn.create')
            return { ok: false, error: 'clientData.type 不是 webauthn.create' };
        if (!sameChallenge(clientData.challenge, input.challenge))
            return { ok: false, error: 'challenge 不匹配' };
        if (!sameOrigin(clientData.origin, input.origin))
            return { ok: false, error: 'origin 不匹配：' + clientData.origin };
        const att = cborDecode(fromB64Url(input.attestationObject));
        const map = att.value;
        if (!(map instanceof Map))
            return { ok: false, error: 'attestationObject 不是 CBOR map' };
        const authDataBuf = mapBytes(map, 'authData');
        if (!authDataBuf)
            return { ok: false, error: 'attestationObject 缺少 authData' };
        const authData = parseAuthData(authDataBuf);
        const expectedRp = crypto.createHash('sha256').update(input.rpId, 'utf8').digest();
        if (!crypto.timingSafeEqual(authData.rpIdHash, expectedRp))
            return { ok: false, error: 'rpIdHash 不匹配' };
        if (!authData.userPresent)
            return { ok: false, error: '认证器未确认用户在场' };
        if (!authData.credentialId || !authData.coseKey)
            return { ok: false, error: 'authData 缺少凭据数据' };
        const cose = coseToJwk(authData.coseKey);
        if (![-7, -257, -8].includes(cose.alg))
            return { ok: false, error: '不支持的签名算法 alg=' + cose.alg };
        return {
            ok: true,
            userVerified: authData.userVerified,
            credential: {
                id: toB64Url(authData.credentialId),
                publicKeyJwk: cose.jwk,
                alg: cose.alg,
                counter: authData.counter,
            },
        };
    }
    catch (e) {
        return { ok: false, error: e instanceof Error ? e.message : String(e) };
    }
}
/** 按 COSE alg 选 node:crypto 的验签参数。 */
function verifySignature(jwk, alg, data, signature) {
    const key = crypto.createPublicKey({ key: jwk, format: 'jwk' });
    if (alg === -7)
        return crypto.verify('sha256', data, { key, dsaEncoding: 'der' }, signature);
    if (alg === -257)
        return crypto.verify('sha256', data, key, signature);
    if (alg === -8)
        return crypto.verify(null, data, key, signature);
    return false;
}
/**
 * 校验登录断言（navigator.credentials.get 的结果）。
 *
 * 验签数据 = authenticatorData ‖ SHA256(clientDataJSON)，签名用注册时存下的公钥验证。
 * 计数器策略：认证器计数器为 0 表示不支持计数（Passkey 常见），此时不比较；
 * 否则**只接受严格递增**（相等视为重放）。这条能挡住「原样重发一次成功响应」。
 */
export function verifyAssertion(input) {
    try {
        const clientData = parseClientData(input.clientDataJSON);
        if (clientData.type !== 'webauthn.get')
            return { ok: false, error: 'clientData.type 不是 webauthn.get' };
        if (!sameChallenge(clientData.challenge, input.challenge))
            return { ok: false, error: 'challenge 不匹配' };
        if (!sameOrigin(clientData.origin, input.origin))
            return { ok: false, error: 'origin 不匹配：' + clientData.origin };
        const authDataBuf = fromB64Url(input.authenticatorData);
        const authData = parseAuthData(authDataBuf);
        const expectedRp = crypto.createHash('sha256').update(input.rpId, 'utf8').digest();
        if (!crypto.timingSafeEqual(authData.rpIdHash, expectedRp))
            return { ok: false, error: 'rpIdHash 不匹配' };
        if (!authData.userPresent)
            return { ok: false, error: '认证器未确认用户在场' };
        const clientDataHash = crypto.createHash('sha256').update(fromB64Url(input.clientDataJSON)).digest();
        const signed = Buffer.concat([authDataBuf, clientDataHash]);
        if (!verifySignature(input.credential.publicKeyJwk, input.credential.alg, signed, fromB64Url(input.signature))) {
            return { ok: false, error: '签名校验失败' };
        }
        const stored = input.credential.counter;
        const next = authData.counter;
        if (next !== 0 && stored !== 0 && next <= stored) {
            return { ok: false, error: '签名计数器未递增（疑似重放）' };
        }
        return { ok: true, counter: next === 0 ? stored : next, userVerified: authData.userVerified };
    }
    catch (e) {
        return { ok: false, error: e instanceof Error ? e.message : String(e) };
    }
}
// -------------------------------------------------------------- challenge
/** 一次性 challenge 仓库：注册/登录各用一份，带 5 分钟有效期。 */
export class ChallengeStore {
    ttlMs;
    max;
    map = new Map();
    constructor(ttlMs = 5 * 60_000, max = 64) {
        this.ttlMs = ttlMs;
        this.max = max;
    }
    /** 发一个 32 字节随机 challenge（base64url）。scope 区分用途，防止注册 challenge 被拿去登录。 */
    issue(scope) {
        this.prune();
        while (this.map.size >= this.max) {
            const first = this.map.keys().next();
            if (first.done)
                break;
            this.map.delete(first.value);
        }
        const challenge = toB64Url(crypto.randomBytes(32));
        this.map.set(challenge, { scope, exp: Date.now() + this.ttlMs });
        return challenge;
    }
    /** 取用（一次性）：scope 不符或已过期都返回 false。 */
    consume(challenge, scope) {
        this.prune();
        const hit = this.map.get(challenge);
        if (!hit)
            return false;
        if (hit.scope !== scope)
            return false;
        this.map.delete(challenge);
        return hit.exp > Date.now();
    }
    prune() {
        const now = Date.now();
        for (const [k, v] of [...this.map])
            if (v.exp <= now)
                this.map.delete(k);
    }
    size() {
        this.prune();
        return this.map.size;
    }
}
//# sourceMappingURL=webauthn.js.map