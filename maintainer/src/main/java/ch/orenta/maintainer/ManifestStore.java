package ch.orenta.maintainer;

import ch.orenta.signature.Namespace;
import ch.orenta.signature.SignatureException;
import ch.orenta.signature.SshSignatureVerifier;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Picks the manifest to act on. A new manifest is taken only with a valid signature (namespace
 * orenta-infra) and a version not lower than the last valid one; the same version must have the same
 * content. The last valid manifest is kept in the state folder, so the maintainer also starts without
 * the configuration folder and never falls back to an older one.
 */
final class ManifestStore {

    /** Last valid manifest with its signature, in one file so that one atomic move replaces both. */
    static final String STATE_FILE = "manifest-state.json";

    private final SshSignatureVerifier verifier;
    private final Path candidate;
    private final Path candidateSig;
    private final Path stateDir;
    private final Journal journal;
    /** What was journaled last in this process; a repeated outcome (E68: no new reason) writes no second line. */
    private String lastJournaled;

    ManifestStore(SshSignatureVerifier verifier, Path candidate, Path candidateSig, Path stateDir) {
        this(verifier, candidate, candidateSig, stateDir, null);
    }

    ManifestStore(SshSignatureVerifier verifier, Path candidate, Path candidateSig, Path stateDir, Journal journal) {
        this.journal = journal;
        this.verifier = verifier;
        this.candidate = candidate;
        this.candidateSig = candidateSig;
        this.stateDir = stateDir;
    }

    /** What was loaded and why; {@code manifest} is empty if there is nothing valid at all. */
    record Result(Optional<Manifest> manifest, String source, String note, String signer) {
    }

    /**
     * Loads the manifest to act on and journals the outcome (R70): every acceptance, every rejection with its
     * reason, and an unchanged state only the first time after the start or when it differs from the last line.
     */
    Result load() {
        Optional<Loaded> stored = readState();
        Journaled outcome = new Journaled();
        Result result = decide(stored, outcome);
        record(stored, outcome, result);
        return result;
    }

    /** What {@link #decide} found out for the journal. */
    private static final class Journaled {
        String kind;
        String reason;
        Long candidateVersion;
        String candidateSha;
    }

    private Result decide(Optional<Loaded> stored, Journaled j) {
        j.candidateSha = candidateSha();
        Loaded candidateLoaded;
        try {
            candidateLoaded = readStrict(candidate, candidateSig);
        } catch (Exception e) {
            j.kind = "rejected";
            j.reason = String.valueOf(e.getMessage());
            return keep(stored, "new manifest rejected: " + e.getMessage());
        }
        j.candidateVersion = candidateLoaded.manifest().version();
        if (stored.isPresent()) {
            Loaded old = stored.get();
            long oldVersion = old.manifest().version();
            long newVersion = candidateLoaded.manifest().version();
            if (newVersion < oldVersion) {
                j.kind = "rejected";
                j.reason = "older version " + newVersion + " than " + oldVersion;
                return keep(stored, "new manifest rejected: version " + newVersion + " is lower than " + oldVersion);
            }
            if (newVersion == oldVersion) {
                if (MessageDigest.isEqual(old.bytes(), candidateLoaded.bytes())) {
                    j.kind = "unchanged";
                    return new Result(Optional.of(old.manifest()), "state", "unchanged, version " + oldVersion, old.fingerprint());
                }
                j.kind = "rejected";
                j.reason = "same version " + newVersion + " with other content";
                return keep(stored, "new manifest rejected: same version " + newVersion + " with other content");
            }
        }
        try {
            persist(candidateLoaded);
        } catch (IOException e) {
            j.kind = "rejected";
            j.reason = "valid but cannot be stored: " + e.getMessage();
            return keep(stored, "new manifest valid but cannot be stored: " + e.getMessage());
        }
        j.kind = "accepted";
        return new Result(Optional.of(candidateLoaded.manifest()), "config",
                "accepted version " + candidateLoaded.manifest().version() + " signed by " + candidateLoaded.signer(),
                candidateLoaded.fingerprint());
    }

    private String candidateSha() {
        try {
            return Files.isRegularFile(candidate) ? HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(candidate))) : null;
        } catch (IOException | java.security.NoSuchAlgorithmException e) {
            return null;
        }
    }

    /** One journal line per outcome (tool "manifest", cause "manifest N"); no values of secrets, only versions and hashes. */
    private void record(Optional<Loaded> stored, Journaled j, Result result) {
        if (journal == null) {
            return;
        }
        long inForce = result.manifest().map(Manifest::version).orElse(0L);
        long oldVersion = stored.map(s -> s.manifest().version()).orElse(0L);
        Map<String, Object> detail = new LinkedHashMap<>();
        String what;
        String actor = result.signer() == null ? "none" : result.signer();
        switch (j.kind == null ? "rejected" : j.kind) {
            case "accepted" -> {
                what = "manifest accepted";
                detail.put("old_version", oldVersion);
                detail.put("new_version", inForce);
                detail.put("sha256", j.candidateSha);
                detail.put("key", actor);
            }
            case "unchanged" -> {
                what = "manifest unchanged";
                detail.put("version", inForce);
                detail.put("sha256", j.candidateSha);
                detail.put("key", actor);
            }
            default -> {
                what = "manifest rejected";
                detail.put("reason", j.reason == null ? result.note() : j.reason);
                detail.put("old_version", oldVersion);
                if (j.candidateVersion != null) {
                    detail.put("new_version", j.candidateVersion);
                }
                if (j.candidateSha != null) {
                    detail.put("sha256", j.candidateSha);
                }
                detail.put("kept_version", inForce);
            }
        }
        String key = what + "|" + detail;
        if (key.equals(lastJournaled)) {
            return;
        }
        try {
            journal.append(new Journal.Entry(what, "manifest", inForce, actor, "manifest", detail));
            lastJournaled = key;
        } catch (IOException e) {
            Main.log("journal", Map.of("problem", String.valueOf(e.getMessage())));
        }
    }

    private Result keep(Optional<Loaded> stored, String note) {
        return stored.map(s -> new Result(Optional.of(s.manifest()), "state", note + "; keeping version " + s.manifest().version(),
                        s.fingerprint()))
                .orElseGet(() -> new Result(Optional.empty(), "none", note + "; no valid manifest, doing nothing", null));
    }

    private record Loaded(Manifest manifest, byte[] bytes, String signature, String signer, String fingerprint) {
    }

    /** The stored manifest is verified again on every read; a damaged state file counts as missing. */
    private Optional<Loaded> readState() {
        Path file = stateDir.resolve(STATE_FILE);
        try {
            if (!Files.isRegularFile(file)) {
                return Optional.empty();
            }
            Map<String, Object> state = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            byte[] bytes = Base64.getDecoder().decode((String) state.get("manifest"));
            return Optional.of(verifyAndParse(bytes, (String) state.get("signature")));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private Loaded readStrict(Path manifest, Path sig) throws IOException, SignatureException {
        if (!Files.isRegularFile(manifest) || !Files.isRegularFile(sig)) {
            throw new IOException("missing " + manifest.getFileName() + " or its signature");
        }
        return verifyAndParse(Files.readAllBytes(manifest), Files.readString(sig, StandardCharsets.US_ASCII));
    }

    private Loaded verifyAndParse(byte[] bytes, String signature) throws SignatureException {
        SshSignatureVerifier.Verified verified = verifier.verify(bytes, signature, Namespace.INFRA);
        Manifest parsed = Manifest.parse(new String(bytes, StandardCharsets.UTF_8));
        return new Loaded(parsed, bytes, signature, verified.key().name(), verified.key().fingerprint());
    }

    private void persist(Loaded loaded) throws IOException {
        Files.createDirectories(stateDir);
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("version", loaded.manifest().version());
        state.put("manifest", Base64.getEncoder().encodeToString(loaded.bytes()));
        state.put("signature", loaded.signature());
        Path tmp = stateDir.resolve(STATE_FILE + ".tmp");
        Files.writeString(tmp, Json.write(state), StandardCharsets.UTF_8);
        Files.move(tmp, stateDir.resolve(STATE_FILE), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
