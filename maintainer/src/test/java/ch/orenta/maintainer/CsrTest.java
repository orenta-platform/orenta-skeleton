package ch.orenta.maintainer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class CsrTest {

    /** One DER element: tag, offset of the value, value length. */
    private record Der(int tag, int start, int length, int offset) {
        int end() {
            return start + length;
        }
    }

    private static Der read(byte[] b, int offset) {
        int tag = b[offset] & 0xff;
        int len = b[offset + 1] & 0xff;
        int start = offset + 2;
        if (len >= 0x80) {
            int n = len & 0x7f;
            len = 0;
            for (int i = 0; i < n; i++) {
                len = (len << 8) | (b[offset + 2 + i] & 0xff);
            }
            start = offset + 2 + n;
        }
        return new Der(tag, start, len, offset);
    }

    @Test
    void theRequestHasTheRightStructureAndAValidSignature() throws Exception {
        KeyPair key = Jws.newKey();
        byte[] csr = Csr.build(key, "wartung.example.ch");

        Der outer = read(csr, 0);
        assertEquals(0x30, outer.tag());
        assertEquals(csr.length, outer.end(), "no trailing bytes");
        Der info = read(csr, outer.start());
        Der algorithm = read(csr, info.end());
        Der signature = read(csr, algorithm.end());
        assertEquals(0x30, info.tag());
        assertEquals(0x30, algorithm.tag());
        assertEquals(0x03, signature.tag());
        assertEquals(csr.length, signature.end());

        Der version = read(csr, info.start());
        assertEquals(0x02, version.tag());
        assertEquals(0, csr[version.start()]);
        Der subject = read(csr, version.end());
        assertEquals(0x30, subject.tag());
        byte[] subjectBytes = Arrays.copyOfRange(csr, subject.offset(), subject.end());
        assertTrue(new String(subjectBytes, StandardCharsets.ISO_8859_1).contains("wartung.example.ch"), "CN");
        Der spki = read(csr, subject.end());
        assertArrayEquals(key.getPublic().getEncoded(), Arrays.copyOfRange(csr, spki.offset(), spki.end()));
        Der attributes = read(csr, spki.end());
        assertEquals(0xa0, attributes.tag());
        assertEquals(info.end(), attributes.end());
        String attr = new String(Arrays.copyOfRange(csr, attributes.start(), attributes.end()), StandardCharsets.ISO_8859_1);
        assertTrue(attr.contains("wartung.example.ch"), "subjectAltName carries the name");

        byte[] signed = Arrays.copyOfRange(csr, info.offset(), info.end());
        byte[] der = Arrays.copyOfRange(csr, signature.start() + 1, signature.end());
        PublicKey pub = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(key.getPublic().getEncoded()));
        Signature v = Signature.getInstance("SHA256withECDSA");
        v.initVerify(pub);
        v.update(signed);
        assertTrue(v.verify(der), "signature over certificationRequestInfo");
        signed[signed.length - 1] ^= 1;
        v.initVerify(pub);
        v.update(signed);
        assertFalse(v.verify(der), "a changed request does not verify");
    }
}
