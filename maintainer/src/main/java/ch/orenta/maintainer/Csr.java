package ch.orenta.maintainer;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;

/**
 * A PKCS#10 certificate request for one DNS name with an EC P-256 key (subject CN and subjectAltName), encoded
 * by hand because the JDK has no public API for it. Only the few DER types needed here.
 */
final class Csr {

    private Csr() {
    }

    private static final byte[] OID_CN = {0x06, 0x03, 0x55, 0x04, 0x03};
    private static final byte[] OID_EXTENSION_REQUEST =
            {0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x09, 0x0e};
    private static final byte[] OID_SAN = {0x06, 0x03, 0x55, 0x1d, 0x11};
    private static final byte[] OID_ECDSA_SHA256 =
            {0x06, 0x08, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x04, 0x03, 0x02};

    static byte[] build(KeyPair key, String dnsName) throws GeneralSecurityException {
        byte[] name = utf8(dnsName);
        byte[] subject = seq(set(seq(OID_CN, tlv(0x0c, name))));
        byte[] spki = key.getPublic().getEncoded();
        byte[] generalNames = seq(tlv(0x82, dnsName.getBytes(StandardCharsets.US_ASCII)));
        byte[] extension = seq(OID_SAN, tlv(0x04, generalNames));
        byte[] attribute = seq(OID_EXTENSION_REQUEST, set(seq(extension)));
        byte[] info = seq(new byte[] {0x02, 0x01, 0x00}, subject, spki, tlv(0xa0, attribute));
        byte[] signature = Jws.es256Der(key.getPrivate(), info);
        byte[] bitString = new byte[signature.length + 1];
        System.arraycopy(signature, 0, bitString, 1, signature.length);
        return seq(info, seq(OID_ECDSA_SHA256), tlv(0x03, bitString));
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] seq(byte[]... parts) {
        return tlv(0x30, concat(parts));
    }

    static byte[] set(byte[]... parts) {
        return tlv(0x31, concat(parts));
    }

    static byte[] tlv(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = value.length;
        if (len < 0x80) {
            out.write(len);
        } else if (len < 0x100) {
            out.write(0x81);
            out.write(len);
        } else {
            out.write(0x82);
            out.write(len >> 8);
            out.write(len & 0xff);
        }
        out.writeBytes(value);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }
}
