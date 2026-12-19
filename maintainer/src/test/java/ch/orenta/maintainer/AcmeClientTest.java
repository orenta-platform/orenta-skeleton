package ch.orenta.maintainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.interfaces.ECPublicKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AcmeClientTest {

    /** An ACME server in memory that checks nonces, urls and kid like a real one would. */
    static final class FakeAcme implements AcmeClient.Http {
        static final String B = "https://acme.test/";
        final Set<String> nonces = new HashSet<>();
        final List<String> calls = new ArrayList<>();
        int counter;
        boolean challenged;
        String csr;
        boolean badNonceOnce = true;

        private AcmeClient.Response r(int status, String body, String... headers) {
            Map<String, String> h = new HashMap<>();
            String n = "n" + (++counter);
            nonces.add(n);
            h.put("replay-nonce", n);
            for (int i = 0; i < headers.length; i += 2) {
                h.put(headers[i], headers[i + 1]);
            }
            return new AcmeClient.Response(status, h, body);
        }

        @Override
        public AcmeClient.Response send(String method, String url, String jose) {
            calls.add(method + " " + url.substring(B.length()));
            if (method.equals("GET")) {
                return r(200, "{\"newNonce\":\"" + B + "nonce\",\"newAccount\":\"" + B + "acct\",\"newOrder\":\"" + B + "order\"}");
            }
            if (method.equals("HEAD")) {
                return r(200, "");
            }
            Map<String, Object> jws = Json.parseObject(jose);
            Map<String, Object> prot = Json.parseObject(new String(Base64.getUrlDecoder().decode((String) jws.get("protected")),
                    StandardCharsets.UTF_8));
            if (!url.equals(prot.get("url")) || !nonces.remove(String.valueOf(prot.get("nonce")))) {
                return r(400, "{\"type\":\"urn:ietf:params:acme:error:malformed\"}");
            }
            if (badNonceOnce && url.endsWith("order")) {
                badNonceOnce = false;
                return r(400, "{\"type\":\"urn:ietf:params:acme:error:badNonce\"}");
            }
            String payload = new String(Base64.getUrlDecoder().decode((String) jws.get("payload")), StandardCharsets.UTF_8);
            String path = url.substring(B.length());
            if (!path.equals("acct") && !(B + "acct/1").equals(prot.get("kid"))) {
                return r(400, "{\"type\":\"urn:ietf:params:acme:error:malformed\",\"detail\":\"kid\"}");
            }
            switch (path) {
                case "acct":
                    assertTrue(prot.containsKey("jwk"), "new account carries the jwk");
                    return r(201, "{\"status\":\"valid\"}", "location", B + "acct/1");
                case "order":
                    assertTrue(payload.contains("wartung.example.ch"));
                    return r(201, "{\"status\":\"pending\",\"authorizations\":[\"" + B + "authz/1\"],\"finalize\":\"" + B + "finalize/1\"}",
                            "location", B + "order/1");
                case "authz/1":
                    return r(200, "{\"status\":\"" + (challenged ? "valid" : "pending") + "\",\"challenges\":["
                            + "{\"type\":\"dns-01\",\"url\":\"" + B + "chall/dns\",\"token\":\"dnsdnsdnsdnsdnsdnsdns\"},"
                            + "{\"type\":\"http-01\",\"url\":\"" + B + "chall/1\",\"token\":\"tok_tok_tok_tok_tok_\"}]}");
                case "chall/1":
                    challenged = true;
                    return r(200, "{\"status\":\"processing\"}");
                case "finalize/1":
                    csr = (String) Json.parseObject(payload).get("csr");
                    return r(200, "{\"status\":\"processing\"}");
                case "order/1":
                    return r(200, csr == null ? "{\"status\":\"ready\"}"
                            : "{\"status\":\"valid\",\"certificate\":\"" + B + "cert/1\"}");
                case "cert/1":
                    assertEquals("", payload, "certificate is fetched with POST-as-GET");
                    return r(200, "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n");
                default:
                    return r(404, "{}");
            }
        }
    }

    @Test
    void runsTheWholeOrderWithHttp01() throws Exception {
        FakeAcme acme = new FakeAcme();
        KeyPair account = Jws.newKey();
        Map<String, String> published = new HashMap<>();
        String pem = new AcmeClient(acme, FakeAcme.B + "dir", ms -> { })
                .issue(account, Jws.newKey(), "wartung.example.ch", null, published::put);
        assertTrue(pem.startsWith("-----BEGIN CERTIFICATE-----"));
        assertEquals("tok_tok_tok_tok_tok_." + Jws.thumbprint((ECPublicKey) account.getPublic()),
                published.get("tok_tok_tok_tok_tok_"), "key authorization is token.thumbprint");
        assertTrue(acme.challenged);
        assertTrue(acme.csr != null && !acme.csr.contains("="), "csr is base64url without padding");
        assertTrue(!acme.calls.contains("POST chall/dns"), "only http-01 is answered");
    }
}
