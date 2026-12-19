package ch.orenta.maintainer;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Flattened JSON Web Signatures with ES256 (ECDSA P-256), as ACME (RFC 8555) needs them. Only what the
 * maintainer uses; the keys are made here and never leave its state folder.
 */
final class Jws {

    private Jws() {
    }

    static KeyPair newKey() throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    static String b64(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    static String b64(String text) {
        return b64(text.getBytes(StandardCharsets.UTF_8));
    }

    /** The public key as JWK, members in the order RFC 7638 needs for the thumbprint. */
    static Map<String, Object> jwk(ECPublicKey key) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("crv", "P-256");
        m.put("kty", "EC");
        m.put("x", b64(fixed(key.getW().getAffineX(), 32)));
        m.put("y", b64(fixed(key.getW().getAffineY(), 32)));
        return m;
    }

    /** RFC 7638 thumbprint of the JWK, base64url. */
    static String thumbprint(ECPublicKey key) throws GeneralSecurityException {
        Map<String, Object> j = jwk(key);
        String canonical = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + j.get("x") + "\",\"y\":\"" + j.get("y") + "\"}";
        return b64(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * A flattened JWS for ACME: {@code kid} once the account exists, otherwise the full {@code jwk}. An empty
     * payload ({@code null}) is the POST-as-GET of RFC 8555.
     */
    static String sign(KeyPair key, String kid, String nonce, String url, Map<String, ?> payload)
            throws GeneralSecurityException {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", "ES256");
        if (kid != null) {
            header.put("kid", kid);
        } else {
            header.put("jwk", jwk((ECPublicKey) key.getPublic()));
        }
        header.put("nonce", nonce);
        header.put("url", url);
        String protectedB64 = b64(Json.write(header));
        String payloadB64 = payload == null ? "" : b64(Json.write(payload));
        byte[] der = es256Der(key.getPrivate(), (protectedB64 + "." + payloadB64).getBytes(StandardCharsets.US_ASCII));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("protected", protectedB64);
        body.put("payload", payloadB64);
        body.put("signature", b64(derToRaw(der)));
        return Json.write(body);
    }

    static byte[] es256Der(PrivateKey key, byte[] data) throws GeneralSecurityException {
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(key);
        s.update(data);
        return s.sign();
    }

    /** ECDSA signature from DER (SEQUENCE of two INTEGERs) to the 64 bytes r||s that JWS wants. */
    static byte[] derToRaw(byte[] der) {
        int pos = 2;
        if ((der[1] & 0x80) != 0) {
            pos = 2 + (der[1] & 0x7f);
        }
        byte[] out = new byte[64];
        for (int i = 0; i < 2; i++) {
            if (der[pos] != 0x02) {
                throw new IllegalArgumentException("not an ECDSA DER signature");
            }
            int len = der[pos + 1];
            byte[] n = java.util.Arrays.copyOfRange(der, pos + 2, pos + 2 + len);
            byte[] f = fixed(new BigInteger(1, n), 32);
            System.arraycopy(f, 0, out, i * 32, 32);
            pos += 2 + len;
        }
        return out;
    }

    static byte[] fixed(BigInteger v, int size) {
        byte[] b = v.toByteArray();
        if (b.length == size) {
            return b;
        }
        byte[] out = new byte[size];
        if (b.length > size) {
            System.arraycopy(b, b.length - size, out, 0, size);
        } else {
            System.arraycopy(b, 0, out, size - b.length, b.length);
        }
        return out;
    }
}
