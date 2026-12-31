package app.kiri.email.mail

import app.kiri.email.data.TlsMode

/** Which password hint fits a provider. */
enum class PasswordHint {
    Generic,
    Gmail,
    AppPassword,
}

/** Server settings suggested from the email domain. The user can change every field. */
data class ServerPreset(
    val imapHost: String,
    val imapPort: Int,
    val imapTls: TlsMode,
    val smtpHost: String,
    val smtpPort: Int,
    val smtpTls: TlsMode,
    val hint: PasswordHint = PasswordHint.Generic,
)

/** Settings for well-known mail providers. Unknown domains are entered by hand. */
object Presets {
    fun domainOf(email: String): String =
        email.trim().substringAfterLast('@', "").lowercase().trim('.')

    /** Microsoft's own mailboxes. They take OAuth only, which Kiri does not have yet. */
    private val OAUTH_ONLY = setOf("outlook.com", "hotmail.com", "live.com", "msn.com")

    /** True when no password can work for [email], so the form can say so before a try. */
    fun needsOAuth(email: String): Boolean = domainOf(email) in OAUTH_ONLY

    fun forEmail(email: String): ServerPreset? = when (domainOf(email)) {
        "gmail.com", "googlemail.com" -> ServerPreset(
            "imap.gmail.com", 993, TlsMode.Implicit,
            "smtp.gmail.com", 465, TlsMode.Implicit, PasswordHint.Gmail,
        )
        "yahoo.com", "yahoo.co.uk", "ymail.com", "rocketmail.com" -> ServerPreset(
            "imap.mail.yahoo.com", 993, TlsMode.Implicit,
            "smtp.mail.yahoo.com", 465, TlsMode.Implicit, PasswordHint.AppPassword,
        )
        "icloud.com", "me.com", "mac.com" -> ServerPreset(
            "imap.mail.me.com", 993, TlsMode.Implicit,
            "smtp.mail.me.com", 587, TlsMode.StartTls, PasswordHint.AppPassword,
        )
        "fastmail.com", "fastmail.fm" -> ServerPreset(
            "imap.fastmail.com", 993, TlsMode.Implicit,
            "smtp.fastmail.com", 465, TlsMode.Implicit, PasswordHint.AppPassword,
        )
        "gmx.com", "gmx.net" -> ServerPreset(
            "imap.gmx.com", 993, TlsMode.Implicit,
            "mail.gmx.com", 587, TlsMode.StartTls,
        )
        "mail.com" -> ServerPreset(
            "imap.mail.com", 993, TlsMode.Implicit,
            "smtp.mail.com", 465, TlsMode.Implicit,
        )
        else -> null
    }
}
