// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Closed-weight model region rule (item 302): the desktop copy of the supported-country lists.
 *
 * <p>The website ({@code lib/platform-ai/ai-region.ts}) is the source of truth; this copy is the offline default and is
 * only ever used to narrow (a platform verdict is re-checked against it; BYOK uses it with the server-observed country).
 * Keep the two in step. UA is left out: each provider supports only part of Ukraine and a country lookup cannot tell which.
 */
@Component
@ConfigurationProperties(prefix = "ai.region")
public class AiRegionProperties {

    /** A server-observed region older than this is treated as unknown (deny). */
    private int cacheTtlHours = 24;

    /** Family (anthropic / openai / google) → ISO 3166-1 alpha-2 codes. */
    private Map<String, List<String>> countries = defaultCountries();

    /** Closed-weight models on our own international server (dev-board#2990). Off by default: a self-hosted server stays as it is. */
    private Server server = new Server();

    public Server getServer() { return server; }
    public void setServer(Server v) { this.server = v; }

    public static class Server {
        /** Families this server may offer (anthropic / openai / google). Empty = open-weight models only. */
        private List<String> families = List.of();
        /** Country database (DB-IP "IP to Country Lite", mmdb) on this server's disk. Empty = no country is ever known. */
        private String countryDb = "";
        /** How long a country seen on a person's request counts; 6 at most. */
        private int lifetimeHours = 6;

        public List<String> getFamilies() { return families; }
        public void setFamilies(List<String> v) { this.families = v; }
        public String getCountryDb() { return countryDb; }
        public void setCountryDb(String v) { this.countryDb = v; }
        public int getLifetimeHours() { return lifetimeHours; }
        public void setLifetimeHours(int v) { this.lifetimeHours = v; }
    }

    public int getCacheTtlHours() { return cacheTtlHours; }
    public void setCacheTtlHours(int v) { this.cacheTtlHours = v; }
    public Map<String, List<String>> getCountries() { return countries; }
    public void setCountries(Map<String, List<String>> v) { this.countries = v; }

    private static List<String> codes(String s) {
        return Arrays.stream(s.trim().split("\\s+")).filter(c -> !c.isBlank()).toList();
    }

    public static Map<String, List<String>> defaultCountries() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        // https://www.anthropic.com/supported-countries (fetched 2026-12-17, page "Effective Nov 12, 2026")
        m.put("anthropic", codes("""
                AL DZ AD AO AG AR AM AU AT AZ BS BH BD BB BE BZ BJ BT BO BA BW BR BN BG BF BI CV KH CM CA CF TD
                CL CO KM CG CD CR CI HR CY CZ DK DJ DM DO EC EG SV GQ ER EE SZ ET FJ FI FR GA GM GE DE GH GR GD GT GN GW GY HT HN
                HU IS IN ID IQ IE IL IT JM JP JO KZ KE KI KW KG LA LV LB LS LR LY LI LT LU MG MW MY MV ML MT MH MR MU MX FM MD MC
                MN ME MA MZ NA NR NP NL NZ NI NE NG MK NO OM PK PW PS PA PG PY PE PH PL PT QA RO RW KN LC VC WS SM ST SA SN RS SC
                SL SG SK SI SO SB ZA KR SS ES LK SD SR SE CH TW TJ TZ TH TL TG TO TT TN TR TM TV UG AE GB US UY UZ VU VA VN ZM ZW"""));
        // https://developers.openai.com/api/docs/supported-countries (fetched 2026-12-17; no date on page;
        // platform.openai.com/docs/supported-countries redirects there)
        m.put("openai", codes("""
                AL DZ AF AX AD AO AG AR AM AW AU AT AZ BS BH BD BB BE BZ BM BJ BT BO BA BW BR BN BG BF BI CV KH CM
                CA KY CF TD CL CO KM CG CD CR CI HR CY CZ DK DJ DM DO EC EG SV GQ ER EE SZ ET FO FJ FI FR GF PF TF GA GM GE DE GH GR
                GD GL GT GP GN GW GY HT VA HN HU IS IN ID IQ IE IL IT JM JP JO KZ KE KI KW KG LA LV LB LS LR LY LI LT LU MG MW MY MV
                ML MT MH MQ MR MU YT MX FM MD MC MN ME MA MZ MM NA NR NP NL NC NZ NI NE NG MK NO OM PK PW PS PA PG PY PE PH PL PT QA
                RE RO RW BL SH KN LC MF PM VC WS SM ST SA SN RS SC SL SG SK SI SB SO ZA KR SS ES LK SR SE CH SD SJ TW TJ TZ TH TL TG
                TO TT TN TR TM TV UG AE GB US UY UZ VU VN WF YE ZM ZW"""));
        // https://aistudio.google.com/docs/available-regions (fetched 2026-12-17; no date on page;
        // ai.google.dev/gemini-api/docs/available-regions redirects there). XK is a user-assigned code.
        m.put("google", codes("""
                AL DZ AS AD AO AI AQ AG AR AM AW AU AT AZ BS BH BD BB BE BZ BJ BM BT BO BA BW BR IO VG BN BG BF BI
                CV KH CM CA BQ KY CF TD CL CX CC CO KM CK CR CI HR CW CZ CD DK DJ DM DO EC EG SV GQ ER EE SZ ET FK FO FJ FI FR GF GA
                GM GE DE GH GI GR GL GD GU GT GG GN GW GY HT HM HN HU IS IN ID IQ IE IM IL IT JM JP JE JO KZ KE KI XK KW KG LA LV LB
                LS LR LY LI LT LU MG MW MY MV ML MT MH MR MU MX FM MD MC MN ME MS MA MZ NA NR NP NL NC NZ NI NE NG NU NF MK MP NO OM
                PK PW PS PA PG PY PE PH PN PL PT PR QA CY CG RO RW RE BL SH KN LC PM VC WS SM ST SA SN RS SC SL SG SK SI SB SO ZA GS
                KR SS ES LK SD SR SE CH SY TW TJ TZ TH TL TG TK TO TT TN TM TC TV TR UG AE GB US UM UY VI UZ VU VA VE VN WF EH YE ZM
                ZW AX"""));
        return m;
    }
}
