// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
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
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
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
    /** The one-time purchases that lift a free limit. */
    private static final List<String> UNLOCKS = List.of("clipboard.unlimited", "stage.unlimited");
    private static final Pattern TOKEN =
            Pattern.compile("\\[\\[((?:brand|company|support|web|source|data|desktop)(?:\\.[a-z]+)?(?::[a-z]{2,8})?)]]");

    private static volatile BrandConfig current = load(path ->
            BrandConfig.class.getResourceAsStream("/brand/" + path),
            id -> id.equals(otherBrand(BrandConfig.class.getResourceAsStream("/brand-build.properties"))));

    private final Folder files;
    private final JsonNode brand;
    /** pricing.json: what the brand sells, by site; empty when the brand has no such file. */
    private final JsonNode pricing;
    /** Whether this is our own product, which always keeps its free limits. */
    private final boolean ownProduct;

    private BrandConfig(Folder files, JsonNode brand, JsonNode pricing, boolean ownProduct) {
        this.files = files;
        this.brand = brand;
        this.pricing = pricing;
        this.ownProduct = ownProduct;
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

    /** Tests only: the brand in a folder, as another brand than ours. */
    static BrandConfig load(Path dir) {
        return load(dir, id -> true);
    }

    /** Tests only: the same with the rule that says whether an id is another brand. */
    static BrandConfig load(Path dir, Predicate<String> isOtherBrand) {
        return load(path -> Files.exists(dir.resolve(path)) ? Files.newInputStream(dir.resolve(path)) : null, isOtherBrand);
    }

    /**
     * The other brand this jar was built for, as the build noted it (src/build/BrandBuild.java); null in our own product.
     * Our free limits are lifted only when this is also the id in brand.json: a missing, broken or old note never does it.
     * The id of our own brand must not be compared here, it would be in the class of every other brand.
     */
    static String otherBrand(InputStream note) {
        if (note == null) return null;
        try (note) {
            java.util.Properties build = new java.util.Properties();
            build.load(note);
            String id = build.getProperty("otherBrand", "").strip();
            return id.isEmpty() ? null : id;
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    private static BrandConfig load(Folder files, Predicate<String> isOtherBrand) {
        try (InputStream in = files.open("brand.json")) {
            if (in == null) throw new IllegalStateException("brand/brand.json is missing from the classpath; build with Maven");
            JsonNode brand = new ObjectMapper().readTree(in);
            // A site that is switched off counts as absent everywhere
            if (brand.path("sites") instanceof ObjectNode sites) {
                SITE_IDS.stream().filter(id -> sites.has(id) && !sites.get(id).path("enabled").asBoolean(true)).forEach(sites::remove);
            }
            BrandConfig config = new BrandConfig(files, brand, pricing(files),
                    !isOtherBrand.test(brand.path("id").asText("")));
            config.requireOwnUnlockPrices();
            return config;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read brand.json", e);
        }
    }

    private static JsonNode pricing(Folder files) throws IOException {
        try (InputStream in = files.open("pricing.json")) {
            return in == null ? MissingNode.getInstance() : new ObjectMapper().readTree(in);
        }
    }

    /**
     * An unlock without a price means "no limit" ({@link #isLimited}). Our own product must never lose its limits because
     * a file is missing, so it does not start then (missingUnlocks() in brand/tools/lib/brand.cjs: the same).
     */
    private void requireOwnUnlockPrices() {
        if (!ownProduct) return;
        for (String site : SITE_IDS) {
            if (!isEnabled(site)) continue;
            for (String unlock : UNLOCKS) {
                if (price(site, "unlocks", unlock) == null) {
                    throw new IllegalStateException("brand/pricing.json has no price for " + site + ".unlocks[\"" + unlock
                            + "\"]; the default brand must have it");
                }
            }
        }
    }

    // ---- what the brand sells (pricing.json) ----

    /**
     * Whether the brand sells something on a site: "pro" (the plan), "topUp" or "marketplace" (paid items). What
     * pricing.json leaves out or leaves empty is not sold: no new order may be made for it and it is not offered. It says
     * nothing about earlier orders: checking and confirming a payment never asks here.
     */
    public boolean sells(String siteId, String block) {
        if (block.equals("pro")) return price(siteId, "pro", "monthly") != null;
        return sold(siteId).path(block).isObject() && !sold(siteId).path(block).isEmpty();
    }

    /** Whether an app shop ("appstore", "googleplay", "wxvp") sells credit on a site. */
    public boolean sellsCreditIn(String shop, String siteId) {
        return !sold(siteId).path("topUp").path("products").path(shop).isEmpty();
    }

    /** The App Store product of the plan; empty when the App Store does not sell it. */
    public String appStorePlan(String siteId) {
        return sells(siteId, "pro") ? sold(siteId).at("/pro/products/appstore").asText("") : "";
    }

    /** An amount in fen (cn) or US cents (intl), for example price("cn", "pro", "monthly"); null when there is none. */
    public Long price(String siteId, String block, String name) {
        JsonNode price = sold(siteId).path(block).path(name);
        return price.isIntegralNumber() && price.asLong() > 0 ? price.asLong() : null;
    }

    /** Whether the free limit that an unlock lifts applies on a site: only where the unlock can be bought. */
    public boolean isLimited(String siteId, String unlock) {
        return ownProduct || price(siteId, "unlocks", unlock) != null;
    }

    /** The prices of a site; null means the default site. */
    private JsonNode sold(String siteId) {
        return pricing.path(siteId == null ? text("sites.default") : siteId);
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
        return text("sites." + siteId + ".hosts." + service);
    }

    /**
     * The site an account address belongs to; everybody who needs an address of "the user's site" asks here first. An
     * address belongs to a site when its origin (scheme, host and port) is the account address of the site, its website, an
     * alias or extra domain of the website or its hosted backend. Nothing is guessed from a part of a domain: any other address,
     * for example a private or staging server, belongs to the default site.
     */
    public String siteOf(String accountUrl) {
        String site = declaredSiteOf(accountUrl);
        return site == null ? text("sites.default") : site;
    }

    /** The same, null for an address that no site declares. */
    public String declaredSiteOf(String accountUrl) {
        String origin = origin(accountUrl);
        if (origin != null) {
            for (String site : sitesDefaultFirst()) if (origin.equals(origin(host(site, "account")))) return site;
            for (String site : sitesDefaultFirst()) {
                if (Stream.concat(webOrigins(site).stream(), altOrigins(site).stream()).anyMatch(web -> origin.equals(origin(web)))) return site;
            }
            for (String site : sitesDefaultFirst()) if (origin.equals(origin(host(site, "cloudBackend")))) return site;
        }
        return null;
    }

    /** Whether an address is on the account server, the website or the first pack mirror of a site. */
    public boolean isOwnAddress(String url, String siteId) {
        String origin = origin(url);
        return origin != null && Stream.of(List.of(String.valueOf(host(siteId, "account"))), webOrigins(siteId), packs(siteId).stream().limit(1).toList())
                .flatMap(List::stream).anyMatch(own -> origin.equals(origin(own)));
    }

    /** Download addresses of the packs of a site, in order. */
    public List<String> packs(String siteId) {
        return list("sites." + siteId + ".hosts.packs");
    }

    /** Hosts of the firm portals of all sites that are switched on, those of the default site first (brand_zip.py: the same). */
    public List<String> firmPortalHosts() {
        return sitesDefaultFirst().stream().flatMap(site -> list("sites." + site + ".hosts.firmPortals").stream())
                .map(portal -> portal.split("/")[0]).distinct().toList();
    }

    /** Hosts from which the desktop app may fetch file bytes through a signed address of this site; empty = never. */
    public List<String> fileDownloadHosts(String siteId) {
        return list("sites." + siteId + ".hosts.fileDownloads");
    }

    /** The same of all sites. */
    public List<String> allFileDownloadHosts() {
        return SITE_IDS.stream().flatMap(site -> fileDownloadHosts(site).stream()).distinct().toList();
    }

    private List<String> sitesDefaultFirst() {
        String first = text("sites.default");
        return SITE_IDS.stream().sorted(java.util.Comparator.comparing(site -> !site.equals(first))).toList();
    }

    /** The same address: scheme, host, port and path, whatever the spelling (upper case, default port, trailing dot or slash). */
    public static boolean sameAddress(String a, String b) {
        String origin = origin(a);
        return origin != null && origin.equals(origin(b)) && path(a).equals(path(b));
    }

    private static String path(String url) {
        URI u = URI.create(url.trim());
        return (u.getRawPath() == null ? "" : u.getRawPath().replaceFirst("/+$", "")) + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
    }

    /** scheme://host:port in lower case with the port filled in and no trailing dot; null when it is no http(s) address. */
    private static String origin(String url) {
        try {
            URI u = url == null ? null : URI.create(url.trim());
            if (u == null || u.getScheme() == null || u.getHost() == null) return null;
            String scheme = u.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("https") && !scheme.equals("http")) return null;
            int port = u.getPort() != -1 ? u.getPort() : scheme.equals("https") ? 443 : 80;
            return scheme + "://" + u.getHost().toLowerCase(Locale.ROOT).replaceFirst("\\.$", "") + ":" + port;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Whether the case library of a site can be used. Its address stays known while it is closed (caseLibraryHosts). */
    public boolean isCaseLibraryOpen(String siteId) {
        return host(siteId, "caseLibrary") != null && !"false".equals(text("sites." + siteId + ".caseLibraryOpen"));
    }

    /** Whether the brand offers an interface language. */
    public boolean offers(String locale) {
        return list("features.locales").contains(locale);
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

    /** The extra domains that serve a site, each with its aliases. */
    private List<String> altOrigins(String siteId) {
        List<String> out = new ArrayList<>();
        String hosts = "sites." + siteId + ".web.altHosts.";
        for (int i = 0; text(hosts + i + ".origin") != null; i++) {
            out.add(text(hosts + i + ".origin"));
            out.addAll(list(hosts + i + ".aliases"));
        }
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
        return resolve(text, locale, UnaryOperator.identity());
    }

    /**
     * The same for a text in a format of its own: every value goes through the escaping of that format (JSON, HTML,
     * JavaScript), so any name keeps the document valid. Only for text we ship, before user data goes in.
     */
    public String resolve(String text, String locale, UnaryOperator<String> escape) {
        return resolve(text, locale, text("sites.default"), escape);
    }

    /** The same with the addresses of one site. */
    public String resolve(String text, String locale, String siteId, UnaryOperator<String> escape) {
        if (text == null || !text.contains("[[")) return text;
        return TOKEN.matcher(text).replaceAll(match -> {
            String value = token(match.group(1), locale, siteId);
            return Matcher.quoteReplacement(value == null ? match.group() : escape.apply(value));
        });
    }

    public String resolveJson(String json, String locale) {
        return resolve(json, locale, value -> new String(JsonStringEncoder.getInstance().quoteAsString(value)));
    }

    /** The same for a message file: message, then language, then text. */
    public Map<String, Map<String, String>> resolveAll(Map<String, Map<String, String>> messages) {
        messages.values().forEach(this::resolveLanguages);
        return messages;
    }

    /**
     * One message in several languages. A language the brand does not offer has no names in brand.json, so it gets the
     * text of an offered one: English, else Chinese.
     */
    public Map<String, String> resolveLanguages(Map<String, String> texts) {
        Map<String, String> original = Map.copyOf(texts);
        String other = offers("en-US") && original.containsKey("en-US") ? "en-US" : "zh-CN";
        texts.replaceAll((locale, text) -> {
            String used = offers(locale) || !original.containsKey(other) ? locale : other;
            return resolve(original.get(used), used);
        });
        return texts;
    }

    private String token(String token, String locale, String siteId) {
        String name = "name.locales." + locale + ".";
        String site = "sites." + siteId + ".";
        return switch (token) {
            case "brand" -> or(text(name + "full"), name());
            case "brand.tagline" -> copy("tagline", locale);
            case "brand.edition" -> copy("edition", locale);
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
    private String copy(String name, String locale) {
        try {
            String copy = file("copy.json");
            if (copy == null) return null;
            JsonNode line = new ObjectMapper().readTree(copy).at("/copy/" + name);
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
     * sites), brand.registry.*, awd.data-dir, brand.keys.registry and brand.keys.pack (PEM text).
     */
    Map<String, Object> properties() {
        Map<String, Object> out = new LinkedHashMap<>();
        flatten("brand", brand, out);
        String site = "brand.sites." + text("sites.default") + ".";
        new LinkedHashMap<>(out).forEach((key, value) -> {
            if (key.startsWith(site)) out.put("brand.default-site." + key.substring(site.length()), value);
        });
        out.put("brand.web-origins", String.join(",", SITE_IDS.stream()
                .filter(this::isEnabled)
                .map(id -> text("sites." + id + ".web.origin")).toList()));
        // Addresses below the registry; empty when the default site has no marketplace
        String registry = host(text("sites.default"), "registry");
        for (String kind : List.of("plugins", "skills", "packs/revoked")) {
            out.put("brand.registry." + kind.replace("packs/", ""), registry == null ? "" : registry + "/" + kind);
        }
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
