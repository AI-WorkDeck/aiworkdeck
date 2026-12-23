// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The brand this backend was built for: names, hosts, public keys, IDs (brand/README.md). Maven copies the brand folder
 * (AWD_BRAND_DIR, else the default brand) to classes/brand/, so the brand of a finished jar cannot be changed.
 *
 * <p>Plain Java on purpose: the program needs it before Spring starts and in classes Spring does not manage. Spring
 * configuration reads the same values as {@code ${brand.*}}, see {@link BrandEnvironmentPostProcessor}.
 *
 * <p>A key the brand leaves out is null or empty here. It never falls back to a value of the default brand.
 */
public final class BrandConfig {

    /** Opens a file of the brand folder; null when it does not exist. */
    interface Folder { InputStream open(String relativePath) throws IOException; }

    private static final List<String> SITE_IDS = List.of("cn", "intl");
    private static final Pattern TOKEN =
            Pattern.compile("\\[\\[((?:brand|company|support|web|source|data|desktop)(?:\\.[a-z]+)?(?::[a-z]{2,8})?)]]");

    private static volatile BrandConfig current = load(path ->
            BrandConfig.class.getResourceAsStream("/brand/" + path));

    private final Folder files;
    private final JsonNode brand;

    private BrandConfig(Folder files, JsonNode brand) {
        this.files = files;
        this.brand = brand;
    }

    public static BrandConfig get() {
        return current;
    }

    /** Tests only: run with another brand folder. Returns the brand used before, to put it back. */
    static BrandConfig use(BrandConfig other) {
        BrandConfig before = current;
        current = other;
        return before;
    }

    static BrandConfig load(Path dir) {
        return load(path -> Files.exists(dir.resolve(path)) ? Files.newInputStream(dir.resolve(path)) : null);
    }

    private static BrandConfig load(Folder files) {
        try (InputStream in = files.open("brand.json")) {
            if (in == null) throw new IllegalStateException("brand/brand.json is missing from the classpath; build with Maven");
            JsonNode brand = new ObjectMapper().readTree(in);
            // A site that is switched off counts as absent everywhere
            if (brand.path("sites") instanceof ObjectNode sites) {
                SITE_IDS.stream().filter(id -> sites.has(id) && !sites.get(id).path("enabled").asBoolean(true)).forEach(sites::remove);
            }
            return new BrandConfig(files, brand);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read brand.json", e);
        }
    }

    // ---- values ----

    /** One value of brand.json by dotted path, for example "ids.totpIssuer"; null when the brand leaves it out. */
    public String text(String path) {
        JsonNode node = node(path);
        return node == null || node.isContainerNode() ? null : value(path, node);
    }

    /** A list of brand.json; empty when the brand leaves it out. */
    public List<String> list(String path) {
        List<String> out = new ArrayList<>();
        JsonNode node = node(path);
        if (node != null) node.forEach(item -> out.add(value(path, item)));
        return out;
    }

    public String id() {
        return text("id");
    }

    /** Product name where no language applies. */
    public String name() {
        return text("name.full");
    }

    public String supportEmail() {
        return text("contact.supportEmail");
    }

    /** null when the brand shows no source-code link. */
    public String sourceUrl() {
        return text("source.url");
    }

    public boolean isEnabled(String siteId) {
        return "true".equals(text("sites." + siteId + ".enabled"));
    }

    /** Address of a service of a site ("account", "caseLibrary", ...); null when the site or the service is absent. */
    public String host(String siteId, String service) {
        String url = text("sites." + siteId + ".hosts." + service);
        return url == null && service.equals("registry") && host(siteId, "account") != null
                ? host(siteId, "account") + "/api/registry" : url;
    }

    /** Whether a host name (exact, any case) is the one of a service of a site. */
    public boolean isHost(String hostName, String siteId, String service) {
        String url = host(siteId, service);
        return url != null && URI.create(url).getHost().equalsIgnoreCase(hostName);
    }

    /** The same service on every site of the brand. */
    public List<String> hosts(String service) {
        return SITE_IDS.stream().map(site -> host(site, service)).filter(url -> url != null).toList();
    }

    /** Lower-case host names of the team case libraries of this brand. */
    public Set<String> caseLibraryHosts() {
        Set<String> out = new LinkedHashSet<>();
        hosts("caseLibrary").forEach(url -> out.add(URI.create(url).getHost().toLowerCase(Locale.ROOT)));
        return out;
    }

    /** Website origins of a site: the main one, then its aliases. */
    public List<String> webOrigins(String siteId) {
        List<String> out = new ArrayList<>();
        if (text("sites." + siteId + ".web.origin") != null) out.add(text("sites." + siteId + ".web.origin"));
        out.addAll(list("sites." + siteId + ".web.aliases"));
        return out;
    }

    /** Domain of a site without "www.", for example "example.com"; null when the brand does not have the site. */
    public String webDomain(String siteId) {
        String origin = text("sites." + siteId + ".web.origin");
        return origin == null ? null : URI.create(origin).getHost().toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
    }

    /** The domains of all sites of the brand. */
    public List<String> webDomains() {
        return SITE_IDS.stream().map(this::webDomain).filter(d -> d != null).toList();
    }

    /** The folder in the user's home for the database, settings, packs and logs. Spring: ${awd.data-dir}. */
    public Path dataDir() {
        return Path.of(System.getProperty("user.home"), text("ids.dataDirName"));
    }

    // ---- files ----

    /** A file of the brand folder; null when it is absent. */
    public InputStream open(String relativePath) throws IOException {
        return files.open(relativePath);
    }

    /** Text of a file of the brand folder; null when it is absent. */
    public String file(String relativePath) {
        try (InputStream in = open(relativePath)) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read brand/" + relativePath, e);
        }
    }

    /** The PEM blocks of the key files named under a path of brand.json, one after the other; empty when none is named. */
    public String publicKeys(String path) {
        List<String> names = text(path) == null ? list(path) : List.of(text(path));
        StringBuilder pem = new StringBuilder();
        for (String name : names) {
            if (name.equals("TODO")) continue;
            String key = file(name);
            if (key == null) throw new IllegalStateException("brand.json " + path + " names " + name + ", which is not in the brand folder");
            pem.append(key.strip()).append('\n');
        }
        return pem.toString();
    }

    // ---- texts ----

    /**
     * Replaces the tokens of a text ([[brand]], [[company]], ...), see "Tokens in texts" in brand/README.md.
     * Addresses come from the default site: the backend writes one text for both sites. A token without a value stays
     * as it is; BrandTextsTest finds those in our own texts.
     */
    public String resolve(String text, String locale) {
        if (text == null || !text.contains("[[")) return text;
        return TOKEN.matcher(text).replaceAll(match -> {
            String value = token(match.group(1), locale);
            return Matcher.quoteReplacement(value == null ? match.group() : value);
        });
    }

    /** The same for JSON text: the values are escaped, so any name keeps the document valid. */
    public String resolveJson(String json, String locale) {
        if (json == null || !json.contains("[[")) return json;
        return TOKEN.matcher(json).replaceAll(match -> {
            String value = token(match.group(1), locale);
            return Matcher.quoteReplacement(value == null ? match.group()
                    : new String(com.fasterxml.jackson.core.io.JsonStringEncoder.getInstance().quoteAsString(value)));
        });
    }

    /** The same for a message file: message, then language, then text. */
    public Map<String, Map<String, String>> resolveAll(Map<String, Map<String, String>> messages) {
        messages.values().forEach(texts -> texts.replaceAll((locale, text) -> resolve(text, locale)));
        return messages;
    }

    private String token(String token, String locale) {
        String name = "name.locales." + locale + ".";
        String site = "sites." + text("sites.default") + ".";
        return switch (token) {
            case "brand" -> or(text(name + "full"), name());
            case "brand.tagline" -> tagline(locale);
            case "brand.short" -> or(text(name + "short"), text("name.short"));
            case "company" -> company("company.legalName.", locale);
            case "company.short" -> company("company.shortName.", locale);
            case "support.email" -> or(text(site + "contactEmail"), supportEmail());
            case "web.origin" -> text(site + "web.origin");
            case "web.host" -> text(site + "web.origin").replaceFirst("^https://", "");
            // Empty when the brand has no such site: whoever shows the text leaves that sentence out (brand/README.md).
            case "web.cn" -> webHost("cn", ".web.origin");
            case "web.intl" -> webHost("intl", ".web.origin");
            case "web.us" -> webHost("intl", ".web.altHosts.0.origin");
            case "web.backends" -> String.join(" / ", Stream.of("cn", "intl")
                    .map(id -> webHost(id, ".hosts.cloudBackend")).filter(h -> !h.isEmpty()).toList());
            case "support.main" -> supportEmail();
            case "source.url" -> or(sourceUrl(), "");
            case "data.dir" -> text("ids.dataDirName");
            case "desktop.port" -> list("ids.ports").get(0);
            default -> token.startsWith("brand:") ? text(name + "forms." + token.substring(6)) : null;
        };
    }

    /** From copy.json, by the rule in brand/README.md. */
    private String tagline(String locale) {
        try {
            String copy = file("copy.json");
            if (copy == null) return null;
            JsonNode line = new ObjectMapper().readTree(copy).at("/copy/tagline");
            String hant = "zh-TW".equals(locale) ? line.path("zh-Hant").asText(null) : null;
            return or(hant, line.path(locale.startsWith("zh") ? "zh" : "en").asText(null));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read copy.json", e);
        }
    }

    private String webHost(String siteId, String path) {
        String url = isEnabled(siteId) ? text("sites." + siteId + path) : null;
        return url == null ? "" : url.replaceFirst("^https://(www\\.)?", "");
    }

    private String company(String path, String locale) {
        String hant = "zh-TW".equals(locale) ? text(path + "zh-Hant") : null;
        return or(hant, text(path + (locale.startsWith("zh") ? "zh" : "en")));
    }

    // ---- Spring properties ----

    /**
     * brand.json as flat properties: "brand.sites.cn.hosts.account". A list is there twice, comma-separated under its name
     * and by index. Added: brand.default-site.* (the block of the default site), brand.web-origins (of all enabled
     * sites), awd.data-dir, brand.keys.registry and brand.keys.pack (PEM text).
     */
    Map<String, Object> properties() {
        Map<String, Object> out = new LinkedHashMap<>();
        flatten("brand", brand, out);
        for (String site : SITE_IDS) {
            if (host(site, "registry") != null) out.put("brand.sites." + site + ".hosts.registry", host(site, "registry"));
        }
        String site = "brand.sites." + text("sites.default") + ".";
        new LinkedHashMap<>(out).forEach((key, value) -> {
            if (key.startsWith(site)) out.put("brand.default-site." + key.substring(site.length()), value);
        });
        out.put("brand.web-origins", String.join(",", SITE_IDS.stream()
                .filter(this::isEnabled)
                .map(id -> text("sites." + id + ".web.origin")).toList()));
        String sms = "messaging.sms.intlTemplate";
        if (text(sms) != null) out.put("brand." + sms, resolve(text(sms), "en-US"));
        out.put("awd.data-dir", "${user.home}/" + text("ids.dataDirName"));
        out.put("brand.keys.registry", publicKeys("trust.registryKeys"));
        if (node("trust.packKeys") != null) out.put("brand.keys.pack", publicKeys("trust.packKeys"));
        return out;
    }

    private void flatten(String key, JsonNode node, Map<String, Object> out) {
        if (node.isObject()) {
            node.fields().forEachRemaining(e -> flatten(key + "." + e.getKey(), e.getValue(), out));
        } else if (node.isArray()) {
            List<String> items = new ArrayList<>();
            for (JsonNode item : node) {
                flatten(key + "[" + items.size() + "]", item, out);
                items.add(value(key, item));
            }
            out.put(key, String.join(",", items));
        } else if (!node.isNull()) {
            out.put(key, value(key, node));
        }
    }

    // ---- internals ----

    private JsonNode node(String path) {
        JsonNode node = brand;
        for (String name : path.split("\\.")) node = node.isArray() ? node.path(Integer.parseInt(name)) : node.path(name);
        return node.isMissingNode() || node.isNull() ? null : node;
    }

    /**
     * Open items ("TODO ...") only occur in development builds of an unfinished brand; release builds are refused by
     * brand/tools/validate.mjs. They show as TODO, and an address becomes one that never resolves, so that it can start.
     */
    private static String value(String path, JsonNode node) {
        String text = node.asText();
        if (!text.startsWith("TODO")) return text;
        return path.contains(".hosts.") || path.contains(".web.") ? "https://todo.invalid" : "TODO";
    }

    private static String or(String value, String other) {
        return value == null || value.isEmpty() ? other : value;
    }
}
