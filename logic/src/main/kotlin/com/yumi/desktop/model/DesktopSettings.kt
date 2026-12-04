package com.yumi.desktop.model

import kotlinx.serialization.Serializable
import java.net.IDN
import com.mydrop.vpn.core.net.isNumericAddress

@Serializable enum class SplitMode { ExceptSelected, OnlySelected }

/** Saved split-tunneling rule set belonging to a single [SplitMode]. */
@Serializable data class SplitRuleSet(
    val applications: List<String> = emptyList(),
    val applicationsEnabled: Boolean = true,
    val domains: List<String> = emptyList(),
    val networks: List<String> = emptyList(),
    val sitesEnabled: Boolean = true,
) {
    /** Total saved rules (apps + domains + IP/CIDR networks), regardless of pause toggles. */
    val ruleCount: Int get() = applications.size + domains.size + networks.size

    /** Rules currently active in the tunnel after taking [applicationsEnabled] and [sitesEnabled] into account. */
    val activeRuleCount: Int
        get() = (if (applicationsEnabled) applications.size else 0) +
            (if (sitesEnabled) domains.size + networks.size else 0)

    /** Turns legacy full executable paths into process names and drops malformed or duplicate entries. */
    fun normalizedApplications(): SplitRuleSet {
        val names = normalizeApplicationNames(applications)
        return if (names == applications) this else copy(applications = names)
    }
}

@Serializable data class DesktopSettings(
    val splitMode: SplitMode = SplitMode.ExceptSelected,
    /** Process names — `chrome.exe` — the way Clash keeps them. Older settings hold full paths,
     *  which [RuleValidation.application] turns into names as they are read. Kept synchronized with
     *  the active [splitMode]'s saved [SplitRuleSet] for backwards compatibility. */
    val applications: List<String> = emptyList(),
    /** Whether [applications] is applied to the tunnel; turning it off keeps the list saved. */
    val applicationsEnabled: Boolean = true,
    val domains: List<String> = emptyList(),
    val networks: List<String> = emptyList(),
    /** Whether [domains] and [networks] are applied to the tunnel; turning it off keeps both saved. */
    val sitesEnabled: Boolean = true,
    /** Independent saved rules for [SplitMode.ExceptSelected]. */
    val exceptSelectedRules: SplitRuleSet? = null,
    /** Independent saved rules for [SplitMode.OnlySelected]. */
    val onlySelectedRules: SplitRuleSet? = null,
    val launchAtLogin: Boolean = false,
    /** Connect the selected server once the service is ready after application startup. */
    val connectOnLaunch: Boolean = false,
    /** Check GitHub in the background and download verified updates. Installation is explicit. */
    val autoUpdate: Boolean = true,
    /** Kept here rather than in the shared [com.mydrop.vpn.core.model.AppSettings]: the phone
     *  takes its accent from the system wallpaper, so this is a window's answer to a question a
     *  phone does not ask. */
    val palette: Palette = Palette.Glacier,
    /** Block everything outside the tunnel until an explicit disconnect. Off by default: a kill
     *  switch nobody asked for looks exactly like a broken internet connection. */
    val killSwitch: Boolean = false,
    /** While connected, the service moves the system timezone onto the selected server's and
     *  silences the system's location sources, so lookups answer with the server's whereabouts;
     *  both are restored on disconnect. Off by default: the system clock visibly moves. */
    val matchServerLocation: Boolean = false,
    /** Russian sites and addresses around the tunnel, by the geo databases, above every
     *  application rule. Inert until the databases are downloaded. */
    val bypassRussia: Boolean = true,
    /** The physical adapter the core sends proxy traffic out of; empty follows the Windows
     *  default route. A name from the tunnel service's own adapter list. */
    val outboundAdapter: String = "",
    /** The shapes behind the glass drift. Off holds them still and costs nothing at all. */
    val liveBackdrop: Boolean = true,
    /**
     * What the window close button (`×`) does.
     *
     * True (default) hides the window into the system tray while keeping the tunnel running;
     * false exits Yumi Desktop completely (disconnecting any active tunnel cleanly).
     */
    val minimizeToTrayOnClose: Boolean = true,
) {
    /** Active rule set represented by the top-level fields. */
    fun activeRules(): SplitRuleSet = SplitRuleSet(
        applications = applications,
        applicationsEnabled = applicationsEnabled,
        domains = domains,
        networks = networks,
        sitesEnabled = sitesEnabled,
    )

    /** Saved rule set for [mode], reading the top-level fields whenever [mode] is active. */
    fun rulesFor(mode: SplitMode): SplitRuleSet = when {
        mode == splitMode -> activeRules()
        mode == SplitMode.ExceptSelected -> exceptSelectedRules ?: SplitRuleSet()
        else -> onlySelectedRules ?: SplitRuleSet()
    }

    /** Copies the top-level rule fields into the currently active [splitMode]'s saved slot. */
    fun syncActiveRules(): DesktopSettings {
        val current = activeRules()
        return when (splitMode) {
            SplitMode.ExceptSelected -> if (exceptSelectedRules == current) this else copy(exceptSelectedRules = current)
            SplitMode.OnlySelected -> if (onlySelectedRules == current) this else copy(onlySelectedRules = current)
        }
    }

    /** Updates the active mode's rules and keeps top-level fields and the active saved slot synchronized. */
    fun updateActiveRules(transform: (SplitRuleSet) -> SplitRuleSet): DesktopSettings {
        val updated = transform(activeRules())
        return when (splitMode) {
            SplitMode.ExceptSelected -> copy(
                applications = updated.applications,
                applicationsEnabled = updated.applicationsEnabled,
                domains = updated.domains,
                networks = updated.networks,
                sitesEnabled = updated.sitesEnabled,
                exceptSelectedRules = updated,
            )
            SplitMode.OnlySelected -> copy(
                applications = updated.applications,
                applicationsEnabled = updated.applicationsEnabled,
                domains = updated.domains,
                networks = updated.networks,
                sitesEnabled = updated.sitesEnabled,
                onlySelectedRules = updated,
            )
        }
    }

    /**
     * Switches to [nextMode], snapshotting the current top-level rules into the outgoing mode's
     * saved slot and loading [nextMode]'s independent saved slot (defaulting to empty).
     */
    fun withSplitMode(nextMode: SplitMode): DesktopSettings {
        if (nextMode == splitMode) return this
        val outgoing = activeRules()
        val incoming = rulesFor(nextMode)
        return when (nextMode) {
            SplitMode.ExceptSelected -> copy(
                splitMode = SplitMode.ExceptSelected,
                applications = incoming.applications,
                applicationsEnabled = incoming.applicationsEnabled,
                domains = incoming.domains,
                networks = incoming.networks,
                sitesEnabled = incoming.sitesEnabled,
                exceptSelectedRules = incoming,
                onlySelectedRules = outgoing,
            )
            SplitMode.OnlySelected -> copy(
                splitMode = SplitMode.OnlySelected,
                applications = incoming.applications,
                applicationsEnabled = incoming.applicationsEnabled,
                domains = incoming.domains,
                networks = incoming.networks,
                sitesEnabled = incoming.sitesEnabled,
                exceptSelectedRules = outgoing,
                onlySelectedRules = incoming,
            )
        }
    }

    /**
     * Normalizes legacy full-path application entries into process names across the active
     * top-level list and both saved per-mode [SplitRuleSet] slots.
     */
    fun normalizedApplications(): DesktopSettings {
        val activeNormalized = normalizeApplicationNames(applications)
        val exceptNormalized = exceptSelectedRules?.normalizedApplications()
        val onlyNormalized = onlySelectedRules?.normalizedApplications()
        if (activeNormalized == applications && exceptNormalized == exceptSelectedRules && onlyNormalized == onlySelectedRules) {
            return this
        }
        return copy(
            applications = activeNormalized,
            exceptSelectedRules = exceptNormalized,
            onlySelectedRules = onlyNormalized,
        ).syncActiveRules()
    }
}

private fun normalizeApplicationNames(raw: List<String>): List<String> =
    raw.mapNotNull { runCatching { RuleValidation.application(it) }.getOrNull() }.distinct()

object RuleValidation {
    fun domain(raw: String): String {
        val value = IDN.toASCII(raw.trim().removePrefix("*.").trimEnd('.')).lowercase()
        require(value.length in 1..253 && !isNumericAddress(value) && value.split('.').all {
            it.length in 1..63 && it.first().isLetterOrDigit() && it.last().isLetterOrDigit() && it.all { c -> c.isLetterOrDigit() || c == '-' }
        }) { "Invalid domain" }
        return value
    }
    fun network(raw: String): String {
        val parts = raw.trim().split('/')
        require(parts.size in 1..2) { "Invalid IP address" }
        val address = parts[0].trim().removeSurrounding("[", "]").trim()
        require(isNumericAddress(address)) { "Invalid IP address" }
        if (parts.size == 1) return address
        val prefix = parts[1].trim().toIntOrNull()
        require(prefix != null && prefix in 0..(if (':' in address) 128 else 32)) { "Invalid prefix" }
        return "$address/$prefix"
    }

    /**
     * An application as a process name: `Telegram.exe` on Windows, `telegram` on unix.
     *
     * Accepts what a person types — `telegram`, `Telegram.exe`, a whole path pasted from a file
     * manager — and keeps only the file name, with `.exe` on the end where that is what a process
     * is called. The case is kept as given: a name picked from the list is spelt as it is on disk,
     * and the service offers a hand-typed one in the spellings people use.
     */
    fun application(raw: String): String {
        val trimmed = raw.trim().trim('"')
        require(trimmed.none { it == '\n' || it == '\r' || it == '\u0000' }) { "Invalid application" }
        val name = trimmed.substringAfterLast('\\').substringAfterLast('/')
        require(name.isNotBlank() && name.trim('.').isNotEmpty() && name.length <= 255) { "Invalid application" }
        require(name.none { it in "<>:\"|?*" || it.code < 0x20 }) { "Invalid application" }
        val windows = System.getProperty("os.name").startsWith("Windows")
        if (windows) return if (name.endsWith(".exe", ignoreCase = true)) name else "$name.exe"
        return name
    }
}
