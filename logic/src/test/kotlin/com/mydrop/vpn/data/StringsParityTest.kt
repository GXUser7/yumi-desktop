package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.AppLanguage
import com.mydrop.vpn.shared.R
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StringsParityTest {
    @Test fun russianAndEnglishStringTablesShareAllKeysAndFormatRoutingStrings() {
        val ruText = checkNotNull(Strings::class.java.getResourceAsStream("/strings-ru.json")).bufferedReader().use { it.readText() }
        val enText = checkNotNull(Strings::class.java.getResourceAsStream("/strings-en.json")).bufferedReader().use { it.readText() }
        val ruObj = Json.parseToJsonElement(ruText).jsonObject
        val enObj = Json.parseToJsonElement(enText).jsonObject

        // Every non-plural string key must exist in both languages and be non-blank.
        val ruRegular = ruObj.keys.filter { '.' !in it }.toSet()
        val enRegular = enObj.keys.filter { '.' !in it }.toSet()
        assertEquals("RU and EN regular string keys must match", ruRegular, enRegular)
        for (key in ruRegular) {
            assertFalse("RU string $key must not be blank", ruObj.getValue(key).jsonPrimitive.content.isBlank())
            assertFalse("EN string $key must not be blank", enObj.getValue(key).jsonPrimitive.content.isBlank())
        }

        // Every plural base ID must exist in both languages.
        val ruPluralBases = ruObj.keys.filter { '.' in it }.map { it.substringBefore('.') }.toSet()
        val enPluralBases = enObj.keys.filter { '.' in it }.map { it.substringBefore('.') }.toSet()
        assertEquals("RU and EN plural IDs must match", ruPluralBases, enPluralBases)

        // Exercise routing strings and plurals in both languages.
        val ru = Strings { AppLanguage.Russian }
        val en = Strings { AppLanguage.English }
        for (s in listOf(ru, en)) {
            assertFalse(s.get(R.string.routing_page_title).startsWith("#"))
            assertTrue(s.get(R.string.routing_summary_except_rules, s.plural(R.plurals.routing_rules_count, 3)).contains("3"))
            assertTrue(s.get(R.string.routing_sites_bulk_error_line, 2, "bad").contains("2"))
            assertTrue(s.plural(R.plurals.routing_apps_count, 1).contains("1"))
            assertTrue(s.plural(R.plurals.routing_sites_count, 5).contains("5"))

            // Exercise redesigned Servers screen strings in both languages.
            assertFalse(s.get(R.string.servers_ping_action).startsWith("#"))
            assertFalse(s.get(R.string.servers_fastest).startsWith("#"))
            assertFalse(s.get(R.string.servers_filter_countries).startsWith("#"))
            assertFalse(s.get(R.string.servers_group_by_country).startsWith("#"))
            assertFalse(s.get(R.string.servers_sources_label).startsWith("#"))
            assertFalse(s.get(R.string.servers_filter_auto).startsWith("#"))
            assertFalse(s.get(R.string.servers_filter_clear).startsWith("#"))
            assertFalse(s.get(R.string.servers_missing_active_title).startsWith("#"))
            assertFalse(s.get(R.string.servers_open_subscriptions).startsWith("#"))
            assertTrue(s.get(R.string.servers_ping_progress, 12, 601).contains("601"))
            assertTrue(s.get(R.string.servers_filtered_count, 7, 601).contains("7"))
            assertTrue(s.get(R.string.servers_reachable_count, 42).contains("42"))

            // Exercise redesigned Settings screen strings in both languages (810..862).
            assertFalse(s.get(R.string.settings_simple_failover).startsWith("#"))
            assertFalse(s.get(R.string.settings_close_action).startsWith("#"))
            assertFalse(s.get(R.string.settings_close_action_tray).startsWith("#"))
            assertFalse(s.get(R.string.settings_close_action_quit).startsWith("#"))
            assertFalse(s.get(R.string.settings_fastest_filter_tooltip).startsWith("#"))
            assertFalse(s.get(R.string.settings_failover_filter_tooltip).startsWith("#"))
            assertFalse(s.get(R.string.error_no_filtered_servers).startsWith("#"))
            assertFalse(s.get(R.string.log_autoselect_no_filtered).startsWith("#"))
            assertTrue(s.get(R.string.settings_header_kicker, "1.2.0").contains("1.2.0"))
            assertTrue(s.get(R.string.settings_header_kicker_portable, "1.2.0").contains("Portable"))
            assertTrue(s.get(R.string.settings_failover_picker_summary_hidden, 1, 2).contains("2"))

            // Exercise Subscriptions redesign & switching strings in both languages (900..928).
            assertFalse(s.get(R.string.servers_badge_switching).startsWith("#"))
            assertFalse(s.get(R.string.subscriptions_subtitle).startsWith("#"))
            assertFalse(s.get(R.string.subscriptions_refresh_all).startsWith("#"))
            assertFalse(s.get(R.string.subscriptions_from_phone).startsWith("#"))
            assertFalse(s.get(R.string.subscriptions_copy_link).startsWith("#"))
            assertFalse(s.get(R.string.subscriptions_link_copied).startsWith("#"))
            assertTrue(s.get(R.string.subscriptions_kicker_active, 2, 3, s.plural(R.plurals.servers, 48)).contains("48"))
            assertTrue(s.get(R.string.subscriptions_refresh_progress, 1, 3).contains("3"))
            assertTrue(s.get(R.string.subscriptions_delete_confirm_body, "Quattro", s.plural(R.plurals.servers, 12)).contains("Quattro"))
            assertTrue(s.get(R.string.subscriptions_quota_percent, 75).contains("75%"))

            // Exercise redesigned Speedtest screen strings in both languages (950..995).
            assertFalse(s.get(R.string.speedtest_title).startsWith("#"))
            assertFalse(s.get(R.string.speedtest_kicker_vpn).startsWith("#"))
            assertFalse(s.get(R.string.speedtest_kicker_direct).startsWith("#"))
            assertFalse(s.get(R.string.speedtest_path_direct).startsWith("#"))
            assertFalse(s.get(R.string.speedtest_copy_result).startsWith("#"))
            assertFalse(s.get(R.string.speedtest_error_title).startsWith("#"))
            assertTrue(s.get(R.string.speedtest_peak_value, "312 Mbps").contains("312"))
            assertTrue(s.get(R.string.speedtest_context_streams_value, 6).contains("6"))
            assertTrue(s.get(R.string.speedtest_summary_format, "Direct", "120 Mbps", "80 Mbps", 24, 3).contains("120"))
        }
    }
}
