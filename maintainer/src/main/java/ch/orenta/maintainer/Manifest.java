package ch.orenta.maintainer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The signed manifest of the infrastructure (namespace orenta-infra). It alone decides what the
 * maintainer may touch; anything not listed is left alone.
 */
record Manifest(long version, String issued, Set<String> allowedImages, List<Target> targets, List<ConfigFile> files) {

    Manifest(long version, String issued, Set<String> allowedImages, List<Target> targets) {
        this(version, issued, allowedImages, targets, List.of());
    }

    enum Mode { OBSERVE, ADOPT, MANAGED, UPDATE }

    /**
     * A configuration file of a shared service that Orenta may not switch itself (E50), e.g. the routes for
     * api and /mcp in the dynamic configuration of Traefik. {@code area} names a folder the maintainer has
     * mounted; the name always starts with {@code orenta-}, so files of others in that folder stay untouched.
     */
    record ConfigFile(String area, String name, String content) {
    }

    static final Pattern AREA = Pattern.compile("[a-z][a-z0-9-]{0,30}");
    static final Pattern FILE_NAME = Pattern.compile("orenta-[a-z0-9][a-z0-9-]{0,60}\\.(yml|yaml|toml|conf|json)");
    static final int MAX_FILE = 64 * 1024;

    record Target(String name, Mode mode, String image, String digest, String config, String configSha256,
                  boolean wanted, Map<String, Object> template, Set<String> secretEnv, Set<String> plainEnv) {

        Target(String name, Mode mode, String image, String digest, String config, String configSha256,
               boolean wanted, Map<String, Object> template) {
            this(name, mode, image, digest, config, configSha256, wanted, template, Set.of(), Set.of());
        }

        Optional<String> configPath() {
            return Optional.ofNullable(config);
        }
    }

    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}");
    private static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    Optional<Target> target(String name) {
        return targets.stream().filter(t -> t.name().equals(name)).findFirst();
    }

    /** Parses and validates; every rule violation is an {@link IllegalArgumentException}. */
    static Manifest parse(String text) {
        Map<String, Object> root = Json.parseObject(text);
        if (!"orenta-infra".equals(root.get("manifest"))) {
            throw new IllegalArgumentException("field 'manifest' must be 'orenta-infra'");
        }
        if (!(root.get("version") instanceof Long version) || version < 1) {
            throw new IllegalArgumentException("field 'version' must be a whole number of at least 1");
        }
        String issued = root.get("issued") instanceof String s ? s : "";

        Set<String> allowed = new HashSet<>();
        if (root.get("allowed_images") instanceof Map<?, ?> images) {
            for (Map.Entry<?, ?> e : images.entrySet()) {
                if (!(e.getValue() instanceof Map<?, ?> rule) || !"digest".equals(rule.get("pin"))) {
                    throw new IllegalArgumentException("allowed image '" + e.getKey() + "' must be pinned by digest");
                }
                allowed.add(String.valueOf(e.getKey()));
            }
        } else if (root.containsKey("allowed_images")) {
            throw new IllegalArgumentException("field 'allowed_images' must be an object");
        }

        if (!(root.get("targets") instanceof List<?> rawTargets)) {
            throw new IllegalArgumentException("field 'targets' must be a list");
        }
        List<Target> targets = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Object raw : rawTargets) {
            Target t = target(raw, allowed);
            if (!names.add(t.name())) {
                throw new IllegalArgumentException("target '" + t.name() + "' is listed twice");
            }
            targets.add(t);
        }
        List<ConfigFile> files = new ArrayList<>();
        if (root.get("files") instanceof List<?> rawFiles) {
            Set<String> seen = new HashSet<>();
            for (Object raw : rawFiles) {
                ConfigFile f = file(raw);
                if (!seen.add(f.area() + "/" + f.name())) {
                    throw new IllegalArgumentException("file '" + f.area() + "/" + f.name() + "' is listed twice");
                }
                files.add(f);
            }
        } else if (root.containsKey("files")) {
            throw new IllegalArgumentException("field 'files' must be a list");
        }
        return new Manifest(version, issued, Set.copyOf(allowed), List.copyOf(targets), List.copyOf(files));
    }

    private static ConfigFile file(Object raw) {
        if (!(raw instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException("every file must be an object");
        }
        String area = str(m, "area");
        String name = str(m, "name");
        String content = m.get("content") instanceof String c ? c : null;
        if (area == null || !AREA.matcher(area).matches()) {
            throw new IllegalArgumentException("file has no valid area: " + area);
        }
        if (name == null || !FILE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("file name must be orenta-<name>.<yml|yaml|toml|conf|json>, got: " + name);
        }
        if (content == null || content.length() > MAX_FILE) {
            throw new IllegalArgumentException(name + ": content must be text of at most " + MAX_FILE + " characters");
        }
        return new ConfigFile(area, name, content);
    }

    @SuppressWarnings("unchecked")
    private static Target target(Object raw, Set<String> allowed) {
        if (!(raw instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException("every target must be an object");
        }
        String name = str(m, "name");
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("target has no valid name: " + name);
        }
        String modeText = str(m, "mode");
        Mode mode;
        try {
            mode = Mode.valueOf(String.valueOf(modeText).toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(name + ": unknown mode '" + modeText + "'");
        }
        String image = str(m, "image");
        String digest = str(m, "digest");
        String config = str(m, "config");
        String configSha256 = str(m, "config_sha256");
        boolean wanted = Boolean.TRUE.equals(m.get("wanted"));
        Map<String, Object> template = m.get("template") instanceof Map<?, ?> tm ? (Map<String, Object>) tm : null;

        if (mode == Mode.MANAGED || mode == Mode.UPDATE) {
            if (image == null || !allowed.contains(image)) {
                throw new IllegalArgumentException(name + ": image '" + image + "' is not in allowed_images");
            }
            if (digest == null || !DIGEST.matcher(digest).matches()) {
                throw new IllegalArgumentException(name + ": digest must be sha256:<64 hex>, got '" + digest + "'");
            }
        }
        if (mode == Mode.MANAGED && template == null) {
            throw new IllegalArgumentException(name + ": mode managed needs a template");
        }
        if (config != null && (configSha256 == null || !SHA256.matcher(configSha256).matches())) {
            throw new IllegalArgumentException(name + ": config_sha256 must be 64 hex characters");
        }
        return new Target(name, mode, image, digest, config, configSha256, wanted, template,
                names(m, "secret_env", name), names(m, "plain_env", name));
    }

    /** Optional list of variable names; for adopt, {@code secret_env} and {@code plain_env} override the guess by name. */
    private static Set<String> names(Map<?, ?> m, String key, String target) {
        Object v = m.get(key);
        if (v == null) {
            return Set.of();
        }
        if (!(v instanceof List<?> list) || !list.stream().allMatch(String.class::isInstance)) {
            throw new IllegalArgumentException(target + ": field '" + key + "' must be a list of names");
        }
        return Set.copyOf(list.stream().map(String.class::cast).toList());
    }

    private static String str(Map<?, ?> m, String key) {
        Object v = m.get(key);
        if (v == null) {
            return null;
        }
        if (!(v instanceof String s)) {
            throw new IllegalArgumentException("field '" + key + "' must be text");
        }
        return s.isEmpty() ? null : s;
    }
}
