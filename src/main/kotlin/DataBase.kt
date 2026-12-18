import util.maskPhone
import kotlinx.html.currentTimeMillis
import org.mindrot.jbcrypt.BCrypt
import java.io.File
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.serialization.Serializable
import java.util.UUID
import kotlin.String

// ─── Multi-tenant owner ───────────────────────────────────────────────────────

/**
 * Represents a shop-chain tenant (owner / SaaS customer).
 * All operational entities (shops, managers, employees, services, customers, etc.)
 * belong to exactly one owner, providing full domain isolation.
 */
@Serializable
data class Owner(
    val id: Int,
    val name: String,
    val slug: String? = null,
    val active: Boolean = true,
    val createdAt: Long = 0L,
)

/**
 * Credentials for an owner admin web-login.
 * One row per owner (UNIQUE on owner_id).
 */
@Serializable
data class OwnerAccount(
    val id: Int,
    val ownerId: Int,
    val username: String,
    /** BCrypt hash — never sent to clients. */
    val passwordHash: String,
    val active: Boolean = true,
    val createdAt: Long = 0L,
)

// ─── Existing entity models ───────────────────────────────────────────────────

@Serializable
data class SimpleEmployee(val id: Int, val name: String)
@Serializable
data class SimpleService(val id: Int, val name: String, val duration: Int)
@Serializable
data class Manager(val id: Int = 0, val name: String, val username: String, val passwordHash: String, val phone: String?)
/** A reliability/telephony event surfaced in the admin log (modem restarts, call-blocking, …). */
data class ReliabilityEvent(
    val id: Int, val createdAt: Long, val severity: String, val category: String,
    val shopId: Int?, val message: String,
)
@Serializable
data class Employee(val id: Int = 0, val name: String, val phone: String?)
@Serializable
data class Shop(val id: Int, val name: String, val address: String?, val directions: String?, val managerId: Int)
@Serializable
data class Service(val id: Int, val name: String, val price: Double, val duration: Int)
@Serializable
data class TimeSlot(val start: Long, val end: Long)
@Serializable
data class Customer(
    val id: Int,
    val phone: String,
    val name: String,
    val status: String,
    val payment: Int,
    val language: Int,
    /** Name resolved from the CallApp directory (null if not yet screened or not found). */
    val callappName: String? = null,
    /** Follow-up star set by a manager; shared by every manager of the owner. */
    val starred: Boolean = false,
)

/**
 * Days a customer stays flagged for deletion before being removed. The flag is visible in
 * WebAdmin throughout, and any activity during the window clears it outright.
 */
const val CUSTOMER_DELETION_GRACE_DAYS: Int = 30

/** A per-number call-recording rule. Admin-only; see docs/call-recording-plan.md. */
data class CallRecordingRule(
    val id: Int,
    val phone: String,
    val active: Boolean,
    /** Why this number is recorded. Required — the documented purpose. */
    val reason: String,
    val createdAt: Long,
    val createdBy: String,
    /** Epoch-ms after which the rule stops applying; null = no expiry. */
    val expiresAt: Long?,
) {
    fun isLive(now: Long = System.currentTimeMillis()): Boolean =
        active && (expiresAt == null || expiresAt > now)
}

/** A stored call recording. The `path` is opaque; the phone number is never in the filename. */
data class CallRecording(
    val id: Int,
    val callId: Int?,
    val phone: String,
    val shopId: Int,
    val direction: String,
    val path: String,
    val startedAt: Long,
    val durationMs: Long?,
    val sizeBytes: Long?,
    val sha256: String?,
    val preserved: Boolean,
)

/** One entry in the call-recording chain of custody. */
data class CallRecordingAccess(
    val id: Int,
    val recordingId: Int?,
    /** enable | disable | play | download | preserve | delete */
    val action: String,
    val actor: String,
    val at: Long,
    val note: String?,
)

/** A customer currently flagged for deletion, for the WebAdmin review list. */
data class FlaggedCustomer(
    val id: Int,
    val phone: String,
    val name: String,
    /** Null means no activity was ever recorded — such customers are never flagged, so this is informational. */
    val lastActivityAt: Long?,
    val flaggedAt: Long,
) {
    /** Epoch-ms at which this customer becomes eligible for deletion. */
    fun deleteAfter(graceDays: Int = CUSTOMER_DELETION_GRACE_DAYS): Long =
        flaggedAt + graceDays * 24L * 60 * 60 * 1000
}


data class BookingTokenInfo(val shopId: Int, val customerId: Int, val token: String)
data class Appointment(
    val id: Int,
    val employeeId: Int,
    val shopId: Int,
    val dateTime: Long,
    val duration: Int,
    val price: Double,
    val status: String = "Waiting",
)
@Serializable
data class AppointmentWithServices(
    val id: Int,
    val employeeId: Int,
    val shopId: Int,
    val dateTime: Long,
    val duration: Int,
    val price: Double,
    val services: List<Service>,
    val employee: Employee?,
    val customer: Customer?,
    /** Workflow status: "Waiting" | "Ongoing" | "Done" */
    val status: String = "Waiting",
    /** Epoch-ms when status was set to Ongoing (null if never started). */
    val ongoingStartedAt: Long? = null,
    /** Epoch-ms when status was set to Done (null if not finished). */
    val completedAt: Long? = null,
    /** Recorded treatment duration in minutes once Done (null until then). */
    val actualDurationMinutes: Int? = null,
    /**
     * Server-computed numeric status: 0=Waiting, 1=Ongoing, 2=Done.
     * Derived from [status] — eliminates any string encoding / locale / casing mismatch.
     */
    val statusCode: Int = 0,
    /**
     * Server-computed (UTC epoch-ms from server clock):
     * true  → 💆 Start action is currently available.
     * Window: appointment start − 30 min  to  appointment start + 2 h.
     */
    val canStartStatus: Boolean = false,
    /**
     * Server-computed: true → ✅ Done action is available.
     * Window: status == Ongoing  AND  appointment start + 2 h not yet elapsed.
     */
    val canDoneStatus: Boolean = false,
    /**
     * Server-computed human hint for the status row,
     * e.g. "Starts in 5 min", "Start available", "In progress", "Expired".
     */
    val statusWindowText: String = "",
)

// ─── Server-side status action enrichment ────────────────────────────────────

/**
 * Enriches a single [AppointmentWithServices] with server-clock-based action booleans
 * ([canStartStatus], [canDoneStatus]) and a human-readable timing hint ([statusWindowText]).
 *
 * Using server time avoids phone timezone / DST / clock-drift issues.
 * The phone UI just reads these booleans directly.
 */
fun AppointmentWithServices.enrichWithStatusActions(now: Long = System.currentTimeMillis()): AppointmentWithServices {
    val code = when (status.trim().lowercase()) { "ongoing" -> 1; "done" -> 2; else -> 0 }
    val startWindowOpen = now >= dateTime - 30 * 60_000L
    val tooOld          = now > dateTime + 2L * 60 * 60_000L
    val canStart        = code == 0 && startWindowOpen && !tooOld
    val canDone         = code == 1 && !tooOld
    val minsToStart     = ((dateTime - now) / 60_000L).toInt()
    val windowText = when {
        tooOld   && code != 2 -> "Expired"
        code == 2              -> ""
        code == 1              -> if (!tooOld) "In progress" else "Expired"
        canStart               -> "Start available"
        minsToStart > 0        -> "Starts in $minsToStart min"
        else                   -> ""
    }
    return copy(statusCode = code, canStartStatus = canStart, canDoneStatus = canDone, statusWindowText = windowText)
}

/** Enriches every item in the list in a single pass. */
fun List<AppointmentWithServices>.enrichWithStatusActions() = map { it.enrichWithStatusActions() }



@Serializable
data class ShopList(val shops: List<Shop>)

@Serializable
data class EmployeeList(val employees: List<Employee>)

@Serializable
data class ServiceList(val services: List<Service>)

@Serializable
data class ShopVoiceConfig(
    val shopId: Int,
    val operatorPhone: String? = null,
    val welcomeOpenMessage: String = "Hello and welcome. We are open.",
    val welcomeClosedMessage: String = "Hello and welcome. We are currently closed.",
    val temporaryOperatorClosed: Boolean = false,
    val temporaryOperatorClosedMessage: String = "Our phones are temporarily unavailable. Please try again in 30 minutes.",
    val businessName: String? = null,
    /** null/"auto" = follow opening hours schedule; "open" or "closed" forces state */
    val phoneOverride: String? = null,
    /** Days to keep SMS + call-log history before auto-deletion.  Default 5. */
    val communicationRetentionDays: Int = 5,
    /**
     * Days of **no activity** after which a customer profile is flagged for deletion.
     * Default 730 (two years). Flagging is not deletion: a flagged customer is listed in
     * WebAdmin and only removed after [CUSTOMER_DELETION_GRACE_DAYS] more days, and any
     * activity in the meantime clears the flag.
     *
     * This is no longer bounded by [communicationRetentionDays] — see `customers.last_activity_at`.
     */
    val customerRetentionDays: Int = 730,
    /**
     * Optional text appended after the generated price list SMS when the manager taps
     * "Send price list" in the messaging interface. Null/blank = no footer appended.
     */
    val smsPriceListFooter: String? = null,
    /**
     * ISO-639-1 language code (e.g. "th") that the shop's staff reads. When set and the
     * translation model is configured, inbound customer SMS are translated into this language
     * for display alongside the original. Null/blank = no SMS translation for this shop.
     */
    val smsTranslateLang: String? = null,
    /**
     * Reject inbound calls whose caller ID the network withheld (see `isWithheldCaller`).
     * Defaults OFF: this silently drops real customers, so each shop opts in deliberately.
     */
    val rejectWithheldCallers: Boolean = false,
)

/**
 * Per-shop self-hosted telephony (Asterisk/Quectel) configuration.
 * Per-shop GSM line configuration. Parallel to ShopVoiceConfig:
 * voice-flow texts live there, the physical line lives here.
 */
@Serializable
data class ShopTelephonyConfig(
    val shopId: Int,
    /**
     * The SIM's IMSI — the STABLE assignment key. A shop is bound to a SIM, not a
     * USB port; the device paths below are resolved from whichever modem currently
     * holds this IMSI, so a SIM moved to another modem follows the shop.
     */
    val imsi: String? = null,
    /** E.164 number of the SIM. Entered manually (not readable from these SIMs). */
    val phoneNumber: String? = null,
    /** SIM carrier, lowercased (e.g. "lebara"); gates carrier-specific actions like the top-up SMS. */
    val carrier: String? = null,
    /** Last-resolved AT/data device for this shop's SIM, e.g. /dev/ttyUSB3. Cached; re-resolved on scan/provision. */
    val modemDataDevice: String? = null,
    /** Last-resolved ALSA device for UAC voice audio, e.g. hw:CARD=EC25Shop1. Cached. */
    val modemAlsaDevice: String? = null,
    /** SIP password the manager app registers with (username = shop{id}-manager). */
    val sipPassword: String? = null,
    /** SIP password the IN-SHOP device registers with (username = shop{id}-phone). */
    val sipPhonePassword: String? = null,
    /** Epoch ms of last successful Asterisk provisioning; null = never. */
    val provisionedAt: Long? = null,
    /** Latest carrier balance reply (raw SMS text from the short code), or null. */
    val balance: String? = null,
    /** Epoch ms when [balance] was received. */
    val balanceAt: Long? = null,
)

// ─── Voice call log ──────────────────────────────────────────────────────────

/** Current state of a tracked inbound call (mirrors Phone flow spec state machine). */
enum class VoiceCallState {
    INCOMING_CALL,
    REJECTED_BLACKLISTED,
    /** Caller withheld their number and the shop rejects those. See [VoiceCallOutcome.WITHHELD_REJECTED]. */
    REJECTED_WITHHELD,
    IDENTIFY_CUSTOMER,
    CHECK_OPENING_HOURS,
    CHECK_TEMP_OPERATOR_CLOSURE,
    UNKNOWN_CUSTOMER_ROUTE,
    KNOWN_CUSTOMER_MENU,
    KNOWN_CUSTOMER_SMS_BOOKING,
    KNOWN_CUSTOMER_OPERATOR_ROUTE,
    OPERATOR_BUSY,
    OPERATOR_WHISPER,
    BRIDGED_TO_OPERATOR,
    CLOSED_MESSAGE,
    TEMPORARY_CLOSED_MESSAGE,
    TERMINATED,
}

enum class VoiceCallOutcome {
    BLACKLIST_REJECTED,
    /** Dropped because the network gave us no caller ID and the shop opted to reject those. */
    WITHHELD_REJECTED,
    CLOSED_HOURS,
    TEMP_OPERATOR_CLOSED,
    OPERATOR_BUSY,
    SMS_SENT,
    OPERATOR_BRIDGED,
    OPERATOR_DECLINED,
    INVALID_MENU_MAX_RETRIES,
    SYSTEM_ERROR,
    IN_PROGRESS,
    STALE,
}

@Serializable
data class VoiceCallRecord(
    val id: Int,
    val shopId: Int,
    val providerCallId: String,
    val fromPhone: String,
    val toPhone: String,
    val customerType: String,          // "unknown" | "known"
    val customerId: Int?,
    /** If the call was linked to a customer, this may contain the customer's name (if set). */
    val customerName: String? = null,
    /** Name resolved from CallApp directory, if screening has run for this phone. */
    val callappName: String? = null,
    val state: String,
    val outcome: String,
    val isActive: Boolean,
    val startedAt: Long,
    val endedAt: Long?,
    val linkedBookingId: Int?,
    val operatorPhone: String?,        // operator target for this call (cross-shop busy detection)
    /** Name of [shopId]; lets the app label a call without a separate shop lookup. */
    val shopName: String? = null,
    /** The caller's customer is starred (follow-up flag). */
    val starred: Boolean = false,
)

@Serializable
data class VoiceCallEvent(
    val id: Int,
    val callId: Int,
    val state: String,
    val note: String?,
    val createdAt: Long,
)

// ─── SMS message history ─────────────────────────────────────────────────────

@Serializable
data class SmsMessage(
    val id: Int,
    val shopId: Int,
    val customerId: Int?,
    /** For outbound: customer phone.  For inbound: sender phone. */
    val counterpartyPhone: String,
    val fromPhone: String,
    val toPhone: String,
    val body: String,
    /** "outbound" | "inbound" */
    val direction: String,
    /** "sent" | "queued" | "failed" | "received" */
    val status: String,
    val providerMessageSid: String?,
    val errorMessage: String?,
    val createdAt: Long,
    /**
     * Cached translation of [body] into the shop's staff language (inbound messages only).
     * Null when translation is disabled, not yet computed, or the message is outbound.
     * Display-only — the app shows this alongside the original [body].
     */
    val translatedBody: String? = null,
)

@Serializable
data class SmsConversationSummary(
    val counterpartyPhone: String,
    val customerId: Int?,
    val customerName: String?,
    /** Name resolved from CallApp directory for this counterparty's phone. */
    val callappName: String? = null,
    val lastBody: String,
    val lastDirection: String,
    val lastAt: Long,
    val unreadCount: Int,
)

@Serializable
data class SmsUnhandledNotification(
    val shopId: Int,
    val shopName: String,
    val counterpartyPhone: String,
    val customerId: Int?,
    val customerName: String?,
    val callappName: String?,
    val lastBody: String,
    val lastAt: Long,
    val unreadCount: Int,
    /** The counterparty's customer is starred (follow-up flag). */
    val starred: Boolean = false,
)

// ─── Search ─────────────────────────────────────────────────────────────────

/** A single SMS message matched by body or translation content. Opens the thread at this message. */
@Serializable
data class SmsSearchHit(
    val messageId: Int,
    val shopId: Int,
    val shopName: String? = null,
    val counterpartyPhone: String,
    val customerId: Int?,
    val customerName: String?,
    val callappName: String?,
    /** "outbound" | "inbound" */
    val direction: String,
    val body: String,
    val translatedBody: String?,
    val createdAt: Long,
    val starred: Boolean = false,
)

/** A conversation matched by counterparty name or number (no body match). Opens the thread. */
@Serializable
data class SmsThreadHit(
    val shopId: Int,
    val shopName: String? = null,
    val counterpartyPhone: String,
    val customerId: Int?,
    val customerName: String?,
    val callappName: String?,
    val lastBody: String,
    val lastAt: Long,
    val starred: Boolean = false,
)

// ─── Group chat ───────────────────────────────────────────────────────────────

/**
 * A message in the manager group chat.
 * [createdAt] is always set by the server to avoid phone/server clock drift.
 */
@Serializable
data class GroupChatMessage(
    val id: Int,
    /** The shop room this message belongs to (shop + its pool managers share it). */
    val shopId: Int,
    /** "manager" | "shop" */
    val senderType: String,
    val senderId: Int,
    val senderName: String,
    val body: String,
    /** Server-side UTC epoch-ms — always calculated on server */
    val createdAt: Long,
)

// ─── CallApp screening result cache ─────────────────────────────────────────

@Serializable
data class CustomerCallAppScreening(
    val customerId: Int,
    /** true if CallApp found the number with a non-blank name */
    val found: Boolean,
    val name: String?,
    val priority: Int?,
    /** raw API status field */
    val apiStatus: Boolean,
    val apiMessage: String?,
    val apiTimestamp: Long?,
    val rawJson: String?,
    /** error message when the HTTP/network call itself failed (null on success) */
    val error: String?,
    /** epoch-ms when this screening result was stored */
    val screenedAt: Long,
    /** number of consecutive API failures since the last success (0 on success) */
    val failureCount: Int = 0,
    /**
     * epoch-ms before which we must not retry a failed lookup.
     * null = either a successful row or a brand-new row.
     */
    val nextRetryAt: Long? = null,
)

// ─── Blacklist ───────────────────────────────────────────────────────────────

/**
 * A blocked number. **The scope is the tenant (owner), not the shop.**
 *
 * Enforcement was already tenant-wide — a block anywhere rejected the caller everywhere — but the
 * rows were keyed per shop and removal only ever touched one row. That asymmetry meant unblocking
 * at one shop silently left the caller blocked by another shop's row, which the app could not even
 * display (its list was per shop). [shopId] is now **provenance only**: the shop whose screen the
 * block was added from. Nothing reads it to decide anything.
 */
@Serializable
data class BlacklistEntry(
    val id: Int,
    /** Provenance: the shop this was added from. NOT a scope — blocking is tenant-wide. */
    val shopId: Int,
    val phoneE164: String,
    val reason: String?,
    /** When the number was FIRST blocked. Re-blocking no longer overwrites this. */
    val createdAt: Long,
    val active: Boolean,
    /** When it was last unblocked, or null if it has never been unblocked. */
    val deactivatedAt: Long? = null,
)

/**
 * One block/unblock transition, so "was this number blocked at 17:10?" is a lookup.
 *
 * It was not answerable before, which is why a reported leak took six hypotheses to settle on
 * 2026-10-16: `created_at` was overwritten on every re-block, and removal wrote nothing at all —
 * no timestamp, no actor. The only reason that case could be resolved was that the call path
 * happened to log its verdict. This table removes the guesswork.
 */
@Serializable
data class BlacklistEvent(
    val id: Int,
    val phoneE164: String,
    /** "block" or "unblock". */
    val action: String,
    /** Who did it, as far as we can tell: "manager:4", "admin", "migration", … */
    val actor: String?,
    /** The shop whose UI was used, when known. Informational. */
    val shopId: Int?,
    val reason: String?,
    val at: Long,
)

@Serializable
data class ShopOpeningHours(
    val shopId: Int,
    /** 1=Mon .. 7=Sun */
    val dayOfWeek: Int,
    /** Minutes since midnight, local shop time */
    val openMinute: Int,
    /** Minutes since midnight, local shop time */
    val closeMinute: Int,
    val closed: Boolean = false,
)

@Serializable
data class EmployeeAvailability(
    val employeeId: Int,
    val shopId: Int,
    val available: Boolean,
)

// ─── Financial reporting ──────────────────────────────────────────────────────

/**
 * A single time-bucket row in a financial report.
 *
 * @param label  Human-readable period label, e.g. "Mon 05/05" or "January"
 * @param earnings  Map from employeeId → earnings in this bucket (0.0 if no activity)
 * @param total  Sum of all employees for this bucket
 */
data class FinancialReportRow(
    val label: String,
    val earnings: Map<Int, Double>,
    val total: Double,
)

/**
 * Full financial report result.
 *
 * @param shop        The shop being reported on
 * @param employees   Ordered list of employees that appear in the report
 * @param rows        One row per day (week/month view) or month (year view)
 * @param employeeTotals  Grand total per employee across all rows
 * @param grandTotal  Grand total across all employees and rows
 */
data class FinancialReport(
    val shop: Shop,
    val employees: List<Employee>,
    val rows: List<FinancialReportRow>,
    val employeeTotals: Map<Int, Double>,
    val grandTotal: Double,
)


class DataBase(dbFileName: String = "ShopManager.db") {
    private val dbFile = File(dbFileName)
    private val connection: Connection

    init {
        Class.forName("org.sqlite.JDBC")
        // Transactions start with BEGIN IMMEDIATE: they take the write lock first and wait for
        // another connection's write, where a deferred read-then-write transaction gets SQLITE_BUSY.
        val dbUrl = "jdbc:sqlite:${dbFile.absolutePath}?transaction_mode=IMMEDIATE"
        connection = DriverManager.getConnection(dbUrl)

        // Wait (up to 5s) for a lock instead of failing immediately with SQLITE_BUSY.
        // NOTE: WAL mode is deliberately NOT enabled. Originally this was because WAL's
        // shared-memory (-shm) mmap was unreliable on the old Upsun network-backed /app/data
        // mount (inbound writes failed after the first). Upsun is now retired and the DB lives
        // on a local disk on the edge box, so that constraint no longer applies — but WAL stays
        // off because the single shared connection already serializes all DB access safely and
        // WAL has not been re-tested. The app uses one connection app-wide.
        try {
            connection.createStatement().use { st ->
                st.execute("PRAGMA busy_timeout=5000;")
            }
        } catch (e: Exception) {
            println("SQLite PRAGMA setup failed: ${e.message}")
        }

        if (dbFile.createNewFile()) {
            println("Database created at: ${dbFile.absolutePath}")
        } else {
            println("Using existing database.")
        }

        createTables()
    }

    private fun createTables() {
        val sqlStatements = listOf(
            """
            CREATE TABLE IF NOT EXISTS app_setting (
                key   TEXT PRIMARY KEY,
                value TEXT
            );
            ""","""
            -- ── Call recording (admin-only) ──────────────────────────────────
            -- Which numbers are recorded. Per-number by design, not blanket: recording every
            -- customer to document one person's threats is disproportionate, and the inbound
            -- dialplan already makes a per-caller decision, so this needs no new mechanism.
            -- `reason` is NOT NULL on purpose: if the purpose cannot be stated, do not record.
            CREATE TABLE IF NOT EXISTS call_recording_rule (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                phone_e164  TEXT NOT NULL,
                active      INTEGER NOT NULL DEFAULT 1,
                reason      TEXT NOT NULL,
                created_at  INTEGER NOT NULL,
                created_by  TEXT NOT NULL,
                expires_at  INTEGER
            );
            ""","""
            CREATE TABLE IF NOT EXISTS call_recording (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                call_id       INTEGER,
                phone_e164    TEXT NOT NULL,
                shop_id       INTEGER NOT NULL,
                direction     TEXT NOT NULL DEFAULT 'inbound',
                path          TEXT NOT NULL,
                started_at    INTEGER NOT NULL,
                duration_ms   INTEGER,
                size_bytes    INTEGER,
                sha256        TEXT,
                preserved     INTEGER NOT NULL DEFAULT 0,
                deleted_at    INTEGER
            );
            ""","""
            -- Chain of custody. Every enable, playback, download, preserve and delete.
            CREATE TABLE IF NOT EXISTS call_recording_access (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                recording_id  INTEGER,
                action        TEXT NOT NULL,
                actor         TEXT NOT NULL,
                at            INTEGER NOT NULL,
                note          TEXT
            );
            ""","""
            -- ── Incident log ─────────────────────────────────────────────────
            -- For what the phone system cannot capture: threats made in person. A
            -- contemporaneous written account is what police and social services work from,
            -- and it gives the recorded calls and SMS the context audio alone lacks.
            CREATE TABLE IF NOT EXISTS incident_report (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                shop_id       INTEGER,
                customer_id   INTEGER,
                phone_e164    TEXT,
                occurred_at   INTEGER NOT NULL,
                channel       TEXT NOT NULL,   -- in_person | phone | sms | other
                witnesses     TEXT,
                account       TEXT NOT NULL,   -- what was said and done
                reported_by   TEXT NOT NULL,
                created_at    INTEGER NOT NULL
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS reliability_event (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                created_at INTEGER NOT NULL,
                severity   TEXT NOT NULL,   -- info | warn | error
                category   TEXT NOT NULL,   -- modem_restart | modem_down | shop_unconnected | ...
                shop_id    INTEGER,
                message    TEXT NOT NULL
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS owners (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                name       TEXT NOT NULL,
                slug       TEXT UNIQUE,
                active     INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS booking_links (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                token TEXT NOT NULL UNIQUE,
                phone TEXT NOT NULL,
                customer_id INTEGER NOT NULL,
                shop_id INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                used INTEGER NOT NULL DEFAULT 0
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS customers (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                phone TEXT NOT NULL,
                name TEXT,
                status TEXT,
                payment INTEGER,
                language INTEGER
            );
            ""","""
            CREATE TABLE IF NOT EXISTS appointments (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                employee_id INTEGER NOT NULL,
                shop_id INTEGER NOT NULL,
                date_time INTEGER NOT NULL,
                duration INTEGER NOT NULL,
                price REAL NOT NULL,
                customer_id INTEGER NOT NULL,
                status TEXT NOT NULL DEFAULT 'Waiting',
                ongoing_started_at INTEGER,
                completed_at INTEGER,
                actual_duration_minutes INTEGER
            );
            ""","""
            CREATE TABLE IF NOT EXISTS appointment_services (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                appointment_id INTEGER NOT NULL,
                service_id INTEGER NOT NULL
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS managers (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                username TEXT UNIQUE NOT NULL,
                password_hash TEXT NOT NULL,
                phone TEXT
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS employees (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                phone TEXT
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS shops (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                address TEXT,
                directions TEXT,
                manager_id INTEGER
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS employee_shop (
                employee_id INTEGER,
                shop_id INTEGER,
                PRIMARY KEY (employee_id, shop_id)
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS account_jobs (
                employee_id INTEGER NOT NULL,
                day TEXT NOT NULL,
                line INTEGER NOT NULL,
                cash INTEGER NOT NULL DEFAULT 0,
                mobilepay INTEGER NOT NULL DEFAULT 0,
                revolut INTEGER NOT NULL DEFAULT 0,
                food INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (employee_id, day, line)
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS account_settled (
                employee_id INTEGER NOT NULL,
                day TEXT NOT NULL,
                settled_at INTEGER NOT NULL,
                PRIMARY KEY (employee_id, day)
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS services (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                price REAL,
                duration INTEGER
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS employee_services (
                employee_id INTEGER,
                service_id INTEGER,
                PRIMARY KEY (employee_id, service_id)
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS shop_voice_config (
                shop_id INTEGER PRIMARY KEY,
                operator_phone TEXT,
                welcome_open_message TEXT,
                welcome_closed_message TEXT,
                temporary_operator_closed INTEGER NOT NULL DEFAULT 0,
                temporary_operator_closed_message TEXT,
                business_name TEXT,
                phone_override TEXT
            );
            """
            ,
            """
            CREATE TABLE IF NOT EXISTS shop_telephony_config (
                shop_id INTEGER PRIMARY KEY,
                -- SIM IMSI: the stable assignment key (a shop is bound to a SIM)
                imsi TEXT,
                -- GSM phone number of the SIM (E.164), entered manually
                phone_number TEXT,
                -- Last-resolved AT/data device (e.g. /dev/ttyUSB3), re-resolved from the IMSI on scan/provision
                modem_data_device TEXT,
                -- Last-resolved ALSA device for UAC voice audio (e.g. hw:CARD=EC25Shop1)
                modem_alsa_device TEXT,
                -- SIP credential the manager app registers with (username = shop{id}-manager)
                sip_password TEXT,
                -- Last successful Asterisk provisioning (epoch ms), null = never provisioned
                provisioned_at INTEGER
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS shop_opening_hours (
                shop_id INTEGER NOT NULL,
                day_of_week INTEGER NOT NULL,
                open_minute INTEGER NOT NULL,
                close_minute INTEGER NOT NULL,
                closed INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (shop_id, day_of_week)
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS phone_blacklist (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                shop_id INTEGER NOT NULL,
                phone_e164 TEXT NOT NULL,
                reason TEXT,
                created_at INTEGER NOT NULL,
                active INTEGER NOT NULL DEFAULT 1,
                UNIQUE(shop_id, phone_e164)
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS phone_blacklist_event (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                owner_id INTEGER,
                phone_e164 TEXT NOT NULL,
                action TEXT NOT NULL,
                actor TEXT,
                shop_id INTEGER,
                reason TEXT,
                at INTEGER NOT NULL
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS voice_call (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                shop_id INTEGER NOT NULL,
                provider_call_id TEXT NOT NULL UNIQUE,
                from_phone TEXT NOT NULL,
                to_phone TEXT NOT NULL,
                customer_type TEXT NOT NULL DEFAULT 'unknown',
                customer_id INTEGER,
                state TEXT NOT NULL DEFAULT 'INCOMING_CALL',
                outcome TEXT NOT NULL DEFAULT 'IN_PROGRESS',
                is_active INTEGER NOT NULL DEFAULT 1,
                started_at INTEGER NOT NULL,
                ended_at INTEGER,
                linked_booking_id INTEGER,
                operator_phone TEXT
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS voice_call_event (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                call_id INTEGER NOT NULL,
                state TEXT NOT NULL,
                note TEXT,
                created_at INTEGER NOT NULL,
                FOREIGN KEY(call_id) REFERENCES voice_call(id)
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS sms_message (
                id                  INTEGER PRIMARY KEY AUTOINCREMENT,
                shop_id             INTEGER NOT NULL,
                customer_id         INTEGER,
                counterparty_phone  TEXT    NOT NULL,
                from_phone          TEXT    NOT NULL,
                to_phone            TEXT    NOT NULL,
                body                TEXT    NOT NULL DEFAULT '',
                direction           TEXT    NOT NULL DEFAULT 'outbound',
                status              TEXT    NOT NULL DEFAULT 'queued',
                provider_message_sid  TEXT,
                error_message       TEXT,
                created_at          INTEGER NOT NULL
            );
            """,
            """
            CREATE TABLE IF NOT EXISTS sms_translation (
                message_id       INTEGER NOT NULL,
                target_lang      TEXT    NOT NULL,
                translated_body  TEXT    NOT NULL,
                created_at       INTEGER NOT NULL,
                PRIMARY KEY (message_id, target_lang),
                FOREIGN KEY (message_id) REFERENCES sms_message(id) ON DELETE CASCADE
            );
            """
        )

        for (sql in sqlStatements) {
            connection.createStatement().use { stmt -> stmt.execute(sql) }
        }

        // Migration: appointment_services had a broken schema where `appointment_id` was the PRIMARY KEY,
        // which prevented multiple services being stored per appointment.
        // We recreate the table with an `id` PK and keep `appointment_id` as a normal FK-ish column.
        try {
            val cols = mutableListOf<String>()
            connection.createStatement().use { stmt ->
                val rs = stmt.executeQuery("PRAGMA table_info(appointment_services)")
                while (rs.next()) cols += rs.getString("name")
            }

            val needsFix = cols.contains("appointment_id") && !cols.contains("id")
            if (needsFix) {
                println("Migrating appointment_services schema...")
                connection.createStatement().use { stmt ->
                    stmt.execute(
                        """
                        CREATE TABLE IF NOT EXISTS appointment_services_new (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            appointment_id INTEGER NOT NULL,
                            service_id INTEGER NOT NULL
                        );
                        """.trimIndent()
                    )
                    // Copy existing rows (best-effort)
                    stmt.execute(
                        """
                        INSERT INTO appointment_services_new (appointment_id, service_id)
                        SELECT appointment_id, service_id FROM appointment_services;
                        """.trimIndent()
                    )
                    stmt.execute("DROP TABLE appointment_services;")
                    stmt.execute("ALTER TABLE appointment_services_new RENAME TO appointment_services;")
                    stmt.execute("CREATE INDEX IF NOT EXISTS idx_appointment_services_appointment_id ON appointment_services(appointment_id);")
                    stmt.execute("CREATE INDEX IF NOT EXISTS idx_appointment_services_service_id ON appointment_services(service_id);")
                }
                println("appointment_services migration complete.")
            }
        } catch (e: Exception) {
            println("appointment_services migration skipped/failed: ${e.message}")
        }

        // Migration: add handled_at to sms_message (safe idempotent ALTER TABLE ADD COLUMN)
        try {
            connection.createStatement().use { stmt ->
                stmt.executeUpdate("ALTER TABLE sms_message ADD COLUMN handled_at INTEGER NULL")
            }
        } catch (_: Exception) {
            // Column already exists — safe to ignore
        }

        // Migration: rename old table if it exists
        try {
            connection.createStatement().use { stmt ->
                stmt.execute("ALTER TABLE employee_specialty RENAME TO employee_services")
            }
        } catch (_: Exception) {
        }

        // Migrations: extend existing tables with new columns
        listOf(
            "ALTER TABLE shop_voice_config ADD COLUMN operator_phone TEXT",
            "ALTER TABLE shop_voice_config ADD COLUMN temporary_operator_closed INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE shop_voice_config ADD COLUMN temporary_operator_closed_message TEXT",
            "ALTER TABLE shop_voice_config ADD COLUMN business_name TEXT",
            "ALTER TABLE shop_voice_config ADD COLUMN phone_override TEXT",
            "ALTER TABLE voice_call ADD COLUMN operator_phone TEXT",
            "ALTER TABLE shop_voice_config ADD COLUMN communication_retention_days INTEGER NOT NULL DEFAULT 5",
            "ALTER TABLE shop_voice_config ADD COLUMN customer_retention_days INTEGER NOT NULL DEFAULT 90",
            // Employee availability per shop (manager controlled): 1=available, 0=unavailable
            "ALTER TABLE employee_shop ADD COLUMN available INTEGER NOT NULL DEFAULT 1",
            // Price-list SMS footer appended when manager taps "Send price list" in the app
            "ALTER TABLE shop_voice_config ADD COLUMN sms_price_list_footer TEXT",
            // ISO-639-1 staff language for inbound-SMS auto-translation (null = disabled)
            "ALTER TABLE shop_voice_config ADD COLUMN sms_translate_lang TEXT",
            // Per-shop opt-in to dropping callers who withhold their number (0 = off)
            "ALTER TABLE shop_voice_config ADD COLUMN reject_withheld_callers INTEGER NOT NULL DEFAULT 0",
            // IMSI-keyed telephony assignment (shop bound to a SIM, not a USB port)
            "ALTER TABLE shop_telephony_config ADD COLUMN imsi TEXT",
            // SIP credential for the in-shop device (internal intercom calls)
            "ALTER TABLE shop_telephony_config ADD COLUMN sip_phone_password TEXT",
            // SIM carrier (e.g. "lebara") — gates carrier-specific actions like the top-up SMS
            "ALTER TABLE shop_telephony_config ADD COLUMN carrier TEXT",
            // Group chat re-keyed per SHOP (pool-aware): the shop + all its pool managers share a room.
            // Legacy manager_id column is kept (NOT NULL, written 0) but no longer the room key.
            "ALTER TABLE group_chat_message ADD COLUMN shop_id INTEGER",
            // Latest carrier balance reply (raw SMS text from the short code) + when it arrived.
            "ALTER TABLE shop_telephony_config ADD COLUMN balance TEXT",
            "ALTER TABLE shop_telephony_config ADD COLUMN balance_at INTEGER",
            // Appointment workflow status tracking
            "ALTER TABLE appointments ADD COLUMN status TEXT NOT NULL DEFAULT 'Waiting'",
            "ALTER TABLE appointments ADD COLUMN ongoing_started_at INTEGER",
            "ALTER TABLE appointments ADD COLUMN completed_at INTEGER",
            "ALTER TABLE appointments ADD COLUMN actual_duration_minutes INTEGER",
            // Token revocation: bump this column to instantly invalidate all existing tokens
            "ALTER TABLE app_account ADD COLUMN token_version INTEGER NOT NULL DEFAULT 0",
            // ── Multi-tenant owner_id columns (Step 1: nullable, backfilled later) ──
            "ALTER TABLE shops     ADD COLUMN owner_id INTEGER",
            "ALTER TABLE managers  ADD COLUMN owner_id INTEGER",
            "ALTER TABLE employees ADD COLUMN owner_id INTEGER",
            // Free text price list per therapist (text and emojis), sent as an SMS from the message thread
            "ALTER TABLE employees ADD COLUMN price_list TEXT",
            // Second MobilePay column of the daily accounts; the existing mobilepay column is MobilePay1
            "ALTER TABLE account_jobs ADD COLUMN mobilepay2 INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE services  ADD COLUMN owner_id INTEGER",
            "ALTER TABLE customers ADD COLUMN owner_id INTEGER",
            "ALTER TABLE app_account ADD COLUMN owner_id INTEGER",
            // ── Tenant-wide blacklist: add owner_id to phone_blacklist ──
            "ALTER TABLE phone_blacklist ADD COLUMN owner_id INTEGER",
            // ── Blacklist history: when a block was lifted, and never clobber created_at again ──
            // Removal used to write nothing, so a lifted block was indistinguishable from one that
            // never existed. See [BlacklistEvent].
            "ALTER TABLE phone_blacklist ADD COLUMN deactivated_at INTEGER",
            // ── Per-manager SIP identity (mgr{id}) for the duty-aware call pool ──
            "ALTER TABLE managers ADD COLUMN sip_password TEXT",
            // Per-manager opt-in: allow opening the web backend (admin UI) inside the app. Default off.
            "ALTER TABLE managers ADD COLUMN web_admin_access INTEGER NOT NULL DEFAULT 0",
            // Per-manager permission: edit duty and call pools from the app. Default off.
            "ALTER TABLE managers ADD COLUMN can_manage_pools INTEGER NOT NULL DEFAULT 0",
            // Owner manager: sees and configures every shop of the owner in the app. Default off.
            "ALTER TABLE managers ADD COLUMN owner_manager INTEGER NOT NULL DEFAULT 0",
            // ── Customer retention: durable activity stamp + two-stage deletion ──
            // Activity used to be inferred from sms_message/voice_call rows, but those are deleted
            // by communication retention FIRST, so a customer looked inactive as soon as their
            // history aged out — capping effective customer retention at the comms window. These
            // two columns decouple them. NULL last_activity_at means "unknown", which never
            // authorises deletion.
            "ALTER TABLE customers ADD COLUMN last_activity_at INTEGER",
            "ALTER TABLE customers ADD COLUMN deletion_flagged_at INTEGER",
            // Follow-up star set by a manager from the app. NULL = not starred. A starred
            // customer is never flagged or deleted by customer retention.
            "ALTER TABLE customers ADD COLUMN starred_at INTEGER",
        ).forEach { sql ->
            try { connection.createStatement().use { it.execute(sql) } } catch (_: Exception) {}
        }

        // Owner foundation: ensure a default owner exists and backfill existing records
        ensureDefaultOwnerAndBackfill()

        // ── Step 4: owner_account table ──────────────────────────────────────
        connection.createStatement().use { it.execute("""
            CREATE TABLE IF NOT EXISTS owner_account (
                id                  INTEGER PRIMARY KEY AUTOINCREMENT,
                owner_id            INTEGER NOT NULL UNIQUE,
                username            TEXT    NOT NULL UNIQUE,
                password_hash       TEXT    NOT NULL,
                active              INTEGER NOT NULL DEFAULT 1,
                created_at          INTEGER NOT NULL
            )
        """.trimIndent()) }

        // Dedicated mobile app accounts (separate from web-admin login)
        connection.createStatement().use { it.execute("""
            CREATE TABLE IF NOT EXISTS app_account (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                ref_type     TEXT NOT NULL,          -- 'manager' | 'shop'
                ref_id       INTEGER NOT NULL,
                username     TEXT NOT NULL UNIQUE,
                password_hash TEXT NOT NULL,
                active       INTEGER NOT NULL DEFAULT 1,
                UNIQUE(ref_type, ref_id)
            )
        """.trimIndent()) }

        // CallApp screening result cache — one row per customer, refreshed every 30 days
        connection.createStatement().use { it.execute("""
            CREATE TABLE IF NOT EXISTS customer_callapp_screening (
                customer_id   INTEGER PRIMARY KEY,
                found         INTEGER NOT NULL DEFAULT 0,
                name          TEXT,
                priority      INTEGER,
                api_status    INTEGER NOT NULL DEFAULT 0,
                api_message   TEXT,
                api_timestamp INTEGER,
                raw_json      TEXT,
                error         TEXT,
                screened_at   INTEGER NOT NULL,
                failure_count INTEGER NOT NULL DEFAULT 0,
                next_retry_at INTEGER
            )
        """.trimIndent()) }

        // Migration: add retry-tracking columns to existing screening rows
        listOf(
            "ALTER TABLE customer_callapp_screening ADD COLUMN failure_count INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE customer_callapp_screening ADD COLUMN next_retry_at INTEGER",
        ).forEach { sql ->
            try { connection.createStatement().use { it.execute(sql) } } catch (_: Exception) {}
        }

        // One-time install tokens for QR-code-based APK installation
        connection.createStatement().use { it.execute("""
            CREATE TABLE IF NOT EXISTS app_install_tokens (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                token        TEXT    NOT NULL UNIQUE,
                apk_filename TEXT    NOT NULL,
                version_code INTEGER NOT NULL,
                version_name TEXT    NOT NULL,
                created_by   TEXT,
                created_at   INTEGER NOT NULL,
                expires_at   INTEGER NOT NULL,
                used_at      INTEGER
            )
        """.trimIndent()) }

        // Group chat — one room per manager, shared with all shops under that manager
        connection.createStatement().use { it.execute("""
            CREATE TABLE IF NOT EXISTS group_chat_message (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                manager_id   INTEGER NOT NULL,
                sender_type  TEXT    NOT NULL,
                sender_id    INTEGER NOT NULL,
                sender_name  TEXT    NOT NULL,
                body         TEXT    NOT NULL,
                created_at   INTEGER NOT NULL
            )
        """.trimIndent()) }
        try {
            connection.createStatement().use { it.execute(
                "CREATE INDEX IF NOT EXISTS idx_group_chat_manager_created ON group_chat_message(manager_id, created_at)"
            ) }
        } catch (_: Exception) {}

        // ── Manager pool per tenant ──────────────────────────────────────────
        // Many-to-many "which managers can receive a shop's calls". shops.manager_id
        // stays as the shop's PRIMARY manager (intercom grouping, group chat, fallback);
        // the covering set for a shop = primary ∪ shop_manager rows. Backfilled from
        // manager_id below so behaviour is unchanged until owners populate pools.
        connection.createStatement().use { it.execute("""
            CREATE TABLE IF NOT EXISTS shop_manager (
                shop_id    INTEGER NOT NULL,
                manager_id INTEGER NOT NULL,
                owner_id   INTEGER,
                created_at INTEGER NOT NULL,
                PRIMARY KEY (shop_id, manager_id)
            )
        """.trimIndent()) }
        try {
            connection.createStatement().use { it.execute(
                "CREATE INDEX IF NOT EXISTS idx_shop_manager_manager ON shop_manager(manager_id)"
            ) }
        } catch (_: Exception) {}

        // Tenant-wide on/off-duty flag per manager. NOTE: an ABSENT row means ON duty -- see
        // isManagerOnDuty(), which is an opt-out model so managers who never touch the toggle keep
        // ringing. The column DEFAULT 0 below only applies to rows that are actually inserted.
        connection.createStatement().use { it.execute("""
            CREATE TABLE IF NOT EXISTS manager_duty (
                manager_id INTEGER PRIMARY KEY,
                owner_id   INTEGER,
                on_duty    INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
        """.trimIndent()) }

        // Quick messages: canned SMS texts, private to the manager who wrote them.
        connection.createStatement().use { it.execute("""
            CREATE TABLE IF NOT EXISTS quick_message (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                manager_id INTEGER NOT NULL,
                owner_id   INTEGER,
                text       TEXT NOT NULL,
                sort_order INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """.trimIndent()) }
        try {
            connection.createStatement().use { it.execute(
                "CREATE INDEX IF NOT EXISTS idx_quick_message_manager ON quick_message(manager_id, sort_order)"
            ) }
        } catch (_: Exception) {}

        // Latest radio/signal telemetry reported by each manager's phone (piggybacked on sip-report).
        // One row per manager, overwritten each report — used to correlate outages with LTE signal
        // and battery level (a phone that dies overnight goes dark; see the battery telemetry).
        connection.createStatement().use { it.execute("""
            CREATE TABLE IF NOT EXISTS manager_signal (
                manager_id       INTEGER PRIMARY KEY,
                rsrp             INTEGER,
                rsrq             INTEGER,
                signal_level     INTEGER,
                signal_dbm       INTEGER,
                transport        TEXT,
                battery_pct      INTEGER,
                battery_charging INTEGER,
                doze_whitelisted INTEGER,
                bg_restricted    INTEGER,
                power_save       INTEGER,
                data_saver       TEXT,
                app_version      TEXT,
                updated_at       INTEGER NOT NULL
            )
        """.trimIndent()) }
        // Defensive migration for a DB that already has an earlier version of the table.
        for (col in listOf(
            "battery_pct INTEGER", "battery_charging INTEGER",
            "doze_whitelisted INTEGER", "bg_restricted INTEGER", "power_save INTEGER", "data_saver TEXT",
            "app_version TEXT",
        )) {
            runCatching { connection.createStatement().use { it.execute("ALTER TABLE manager_signal ADD COLUMN $col") } }
        }

        ensureManagerPoolBackfill()

        // Push device tokens (FCM) — one row per (ref_type, ref_id, token). Used to
        // push-wake on-duty managers on an incoming call. Firebase creds are supplied
        // via env; without them the push layer is a no-op (see telephony/PushService).
        connection.createStatement().use { it.execute("""
            CREATE TABLE IF NOT EXISTS device_token (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                ref_type    TEXT    NOT NULL,          -- 'manager' | 'shop'
                ref_id      INTEGER NOT NULL,
                token       TEXT    NOT NULL UNIQUE,
                platform    TEXT,
                device_name TEXT,
                updated_at  INTEGER NOT NULL
            )
        """.trimIndent()) }
        try {
            connection.createStatement().use { it.execute(
                "CREATE INDEX IF NOT EXISTS idx_device_token_ref ON device_token(ref_type, ref_id)"
            ) }
        } catch (_: Exception) {}

        // Performance indexes for the high-frequency polling queries (SMS threads/conversations
        // and the every-2s active-calls poll). Without these, each poll is a full table scan that
        // gets slower as messages accumulate. CREATE INDEX IF NOT EXISTS is idempotent, so this
        // runs harmlessly on every startup and backfills existing databases.
        listOf(
            // SMS thread fetch + "latest message per conversation" lookups.
            "CREATE INDEX IF NOT EXISTS idx_sms_shop_phone_created ON sms_message(shop_id, counterparty_phone, created_at)",
            // unhandled-count + per-conversation unread subquery (covering).
            "CREATE INDEX IF NOT EXISTS idx_sms_shop_dir_handled ON sms_message(shop_id, direction, handled_at)",
            // Idempotency guard against duplicate inbound inserts (webhook/handler retries).
            // Partial index so the many outbound rows with NULL sid do not collide.
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_sms_provider_sid ON sms_message(provider_message_sid) WHERE provider_message_sid IS NOT NULL",
            // Active-calls poll: WHERE shop_id=? AND is_active=1 ORDER BY started_at DESC.
            "CREATE INDEX IF NOT EXISTS idx_voice_call_shop_active_started ON voice_call(shop_id, is_active, started_at)",
            // Customer-retention lookups are by phone/customer alone, so the compound indexes above
            // (both led by shop_id) cannot serve them. Measured on the live DB (1372 customers,
            // 11379 SMS, 1034 calls): the eligibility predicate took 5.6s of full table scans
            // without these and 22ms with them. It runs hourly on the single serialized SQLite
            // connection, so 5.6s is 5.6s of blocked SMS and call logging.
            "CREATE INDEX IF NOT EXISTS idx_sms_counterparty ON sms_message(counterparty_phone)",
            "CREATE INDEX IF NOT EXISTS idx_sms_customer ON sms_message(customer_id)",
            "CREATE INDEX IF NOT EXISTS idx_voice_call_from_phone ON voice_call(from_phone)",
            "CREATE INDEX IF NOT EXISTS idx_voice_call_customer ON voice_call(customer_id)",
            "CREATE INDEX IF NOT EXISTS idx_appointments_customer ON appointments(customer_id)",
            "CREATE INDEX IF NOT EXISTS idx_blacklist_phone_active ON phone_blacklist(phone_e164, active)",
            // History lookups are always "this number, in time order".
            "CREATE INDEX IF NOT EXISTS idx_blacklist_event_phone ON phone_blacklist_event(phone_e164, at)",
        ).forEach { sql ->
            try {
                connection.createStatement().use { it.execute(sql) }
            } catch (e: Exception) {
                println("Index creation skipped/failed: ${e.message} — $sql")
            }
        }

        println("All tables ready.")
    }

    // === Shop voice config ===

    fun getShopVoiceConfig(shopId: Int): ShopVoiceConfig {
        val sql = """
            SELECT shop_id, operator_phone, welcome_open_message, welcome_closed_message,
                   temporary_operator_closed, temporary_operator_closed_message, business_name, phone_override,
                   communication_retention_days, customer_retention_days, sms_price_list_footer,
                   sms_translate_lang, reject_withheld_callers
            FROM shop_voice_config WHERE shop_id = ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            return if (rs.next()) {
                ShopVoiceConfig(
                    shopId = rs.getInt("shop_id"),
                    operatorPhone = rs.getString("operator_phone"),
                    welcomeOpenMessage = rs.getString("welcome_open_message") ?: ShopVoiceConfig(shopId).welcomeOpenMessage,
                    welcomeClosedMessage = rs.getString("welcome_closed_message") ?: ShopVoiceConfig(shopId).welcomeClosedMessage,
                    temporaryOperatorClosed = rs.getInt("temporary_operator_closed") != 0,
                    temporaryOperatorClosedMessage = rs.getString("temporary_operator_closed_message")
                        ?: ShopVoiceConfig(shopId).temporaryOperatorClosedMessage,
                    businessName = rs.getString("business_name"),
                    phoneOverride = rs.getString("phone_override"),
                    communicationRetentionDays = try { rs.getInt("communication_retention_days").takeIf { !rs.wasNull() } ?: 5 } catch (_: Exception) { 5 },
                    customerRetentionDays = try { rs.getInt("customer_retention_days").takeIf { !rs.wasNull() } ?: 730 } catch (_: Exception) { 730 },
                    smsPriceListFooter = try { rs.getString("sms_price_list_footer")?.trim()?.takeIf { it.isNotBlank() } } catch (_: Exception) { null },
                    smsTranslateLang = try { rs.getString("sms_translate_lang")?.trim()?.takeIf { it.isNotBlank() } } catch (_: Exception) { null },
                    rejectWithheldCallers = try { rs.getInt("reject_withheld_callers") != 0 } catch (_: Exception) { false },
                )
            } else {
                ShopVoiceConfig(shopId)
            }
        }
    }

    fun upsertShopVoiceConfig(config: ShopVoiceConfig) {
        val sql = """
            INSERT INTO shop_voice_config (shop_id, operator_phone, welcome_open_message,
                welcome_closed_message, temporary_operator_closed, temporary_operator_closed_message,
                business_name, phone_override, communication_retention_days, customer_retention_days,
                sms_price_list_footer, sms_translate_lang, reject_withheld_callers)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(shop_id) DO UPDATE SET
                operator_phone = excluded.operator_phone,
                welcome_open_message = excluded.welcome_open_message,
                welcome_closed_message = excluded.welcome_closed_message,
                temporary_operator_closed = excluded.temporary_operator_closed,
                temporary_operator_closed_message = excluded.temporary_operator_closed_message,
                business_name = excluded.business_name,
                phone_override = excluded.phone_override,
                communication_retention_days = excluded.communication_retention_days,
                customer_retention_days = excluded.customer_retention_days,
                sms_price_list_footer = excluded.sms_price_list_footer,
                sms_translate_lang = excluded.sms_translate_lang,
                reject_withheld_callers = excluded.reject_withheld_callers
        """.trimIndent()

        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, config.shopId)
            stmt.setString(2, config.operatorPhone)
            stmt.setString(3, config.welcomeOpenMessage)
            stmt.setString(4, config.welcomeClosedMessage)
            stmt.setInt(5, if (config.temporaryOperatorClosed) 1 else 0)
            stmt.setString(6, config.temporaryOperatorClosedMessage)
            stmt.setString(7, config.businessName)
            stmt.setString(8, config.phoneOverride)
            stmt.setInt(9, config.communicationRetentionDays)
            stmt.setInt(10, config.customerRetentionDays)
            stmt.setString(11, config.smsPriceListFooter?.trim()?.takeIf { it.isNotBlank() })
            stmt.setString(12, config.smsTranslateLang?.trim()?.takeIf { it.isNotBlank() })
            stmt.setInt(13, if (config.rejectWithheldCallers) 1 else 0)
            stmt.executeUpdate()
        }
    }

    // ─── Self-hosted telephony (Asterisk/Quectel) config ─────────────────────

    private fun readTelephonyRow(rs: java.sql.ResultSet) = ShopTelephonyConfig(
        shopId = rs.getInt("shop_id"),
        imsi = rs.getString("imsi"),
        phoneNumber = rs.getString("phone_number"),
        carrier = rs.getString("carrier"),
        modemDataDevice = rs.getString("modem_data_device"),
        modemAlsaDevice = rs.getString("modem_alsa_device"),
        sipPassword = rs.getString("sip_password"),
        sipPhonePassword = rs.getString("sip_phone_password"),
        provisionedAt = rs.getLong("provisioned_at").takeIf { !rs.wasNull() },
        balance = rs.getString("balance"),
        balanceAt = rs.getLong("balance_at").takeIf { !rs.wasNull() },
    )

    private val telephonySelect =
        "SELECT shop_id, imsi, phone_number, carrier, modem_data_device, modem_alsa_device, sip_password, sip_phone_password, provisioned_at, balance, balance_at FROM shop_telephony_config"

    /** Stores the latest carrier balance reply (raw SMS text from the short code) for a shop. */
    fun setShopBalance(shopId: Int, text: String, at: Long) {
        connection.prepareStatement(
            "UPDATE shop_telephony_config SET balance = ?, balance_at = ? WHERE shop_id = ?"
        ).use { stmt ->
            stmt.setString(1, text)
            stmt.setLong(2, at)
            stmt.setInt(3, shopId)
            stmt.executeUpdate()
        }
    }

    fun getShopTelephonyConfig(shopId: Int): ShopTelephonyConfig {
        connection.prepareStatement("$telephonySelect WHERE shop_id = ?").use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            return if (rs.next()) readTelephonyRow(rs) else ShopTelephonyConfig(shopId)
        }
    }

    /** Shop id currently assigned to this SIM IMSI, or null. */
    fun findShopIdByImsi(imsi: String): Int? {
        val norm = imsi.trim()
        if (norm.isBlank()) return null
        connection.prepareStatement("SELECT shop_id FROM shop_telephony_config WHERE imsi = ? LIMIT 1").use { stmt ->
            stmt.setString(1, norm)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt("shop_id") else null
        }
    }

    /** All shops bound to a SIM (imsi set) — the assignment source of truth. */
    fun getAllConfiguredShopTelephonyConfigs(): List<ShopTelephonyConfig> {
        val result = mutableListOf<ShopTelephonyConfig>()
        connection.prepareStatement(
            "$telephonySelect WHERE imsi IS NOT NULL AND trim(imsi) != '' ORDER BY shop_id"
        ).use { stmt ->
            val rs = stmt.executeQuery()
            while (rs.next()) result += readTelephonyRow(rs)
        }
        return result
    }

    fun upsertShopTelephonyConfig(config: ShopTelephonyConfig) {
        val sql = """
            INSERT INTO shop_telephony_config
                (shop_id, imsi, phone_number, carrier, modem_data_device, modem_alsa_device, sip_password, sip_phone_password, provisioned_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(shop_id) DO UPDATE SET
                imsi = excluded.imsi,
                phone_number = excluded.phone_number,
                carrier = excluded.carrier,
                modem_data_device = excluded.modem_data_device,
                modem_alsa_device = excluded.modem_alsa_device,
                sip_password = excluded.sip_password,
                sip_phone_password = excluded.sip_phone_password,
                provisioned_at = excluded.provisioned_at
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, config.shopId)
            stmt.setString(2, config.imsi?.trim()?.takeIf { it.isNotBlank() })
            stmt.setString(3, config.phoneNumber?.trim()?.takeIf { it.isNotBlank() })
            stmt.setString(4, config.carrier?.trim()?.lowercase()?.takeIf { it.isNotBlank() })
            stmt.setString(5, config.modemDataDevice?.trim()?.takeIf { it.isNotBlank() })
            stmt.setString(6, config.modemAlsaDevice?.trim()?.takeIf { it.isNotBlank() })
            stmt.setString(7, config.sipPassword?.takeIf { it.isNotBlank() })
            stmt.setString(8, config.sipPhonePassword?.takeIf { it.isNotBlank() })
            if (config.provisionedAt != null) stmt.setLong(9, config.provisionedAt) else stmt.setNull(9, java.sql.Types.BIGINT)
            stmt.executeUpdate()
        }
    }

    /** Clears any shop currently bound to [imsi] except [keepShopId] (a SIM maps to one shop). */
    fun clearImsiFromOtherShops(imsi: String, keepShopId: Int) {
        connection.prepareStatement(
            "UPDATE shop_telephony_config SET imsi = NULL WHERE imsi = ? AND shop_id != ?"
        ).use { stmt ->
            stmt.setString(1, imsi.trim())
            stmt.setInt(2, keepShopId)
            stmt.executeUpdate()
        }
    }

    fun markShopTelephonyProvisioned(shopId: Int, atMs: Long = System.currentTimeMillis()) {
        connection.prepareStatement(
            "UPDATE shop_telephony_config SET provisioned_at = ? WHERE shop_id = ?"
        ).use { stmt ->
            stmt.setLong(1, atMs)
            stmt.setInt(2, shopId)
            stmt.executeUpdate()
        }
    }

    /** Upsert only the phone override without overwriting other voice config fields. */
    fun upsertShopPhoneOverride(shopId: Int, phoneOverride: String?) {
        val sql = """
            INSERT INTO shop_voice_config (shop_id, phone_override)
            VALUES (?, ?)
            ON CONFLICT(shop_id) DO UPDATE SET
                phone_override = excluded.phone_override
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setString(2, phoneOverride)
            stmt.executeUpdate()
        }
    }

    /** Opening-hours check only (ignores overrides). */
    fun isShopOpenByScheduleNow(shopId: Int, zoneId: ZoneId = ZoneId.of("Europe/Copenhagen")): Boolean {
        val now = ZonedDateTime.now(zoneId)
        val dow = now.dayOfWeek.value // 1=Mon..7=Sun
        ensureDefaultShopOpeningHours(shopId)
        val row = getShopOpeningHours(shopId).firstOrNull { it.dayOfWeek == dow } ?: return true
        if (row.closed) return false
        val minutes = now.hour * 60 + now.minute
        return minutes in row.openMinute until row.closeMinute
    }

    // =========================================================================
    // Phone blacklist
    // =========================================================================

    /**
     * Whether a single shop's own row is active. **Not an enforcement check** — blocking is
     * tenant-wide, so asking one shop gives the wrong answer for every other shop of that tenant.
     * Use [isPhoneBlockedForShop]. Kept only for inspecting provenance.
     */
    @Deprecated("Blocking is tenant-wide; use isPhoneBlockedForShop", ReplaceWith("isPhoneBlockedForShop(shopId, phone)"))
    fun isPhoneBlacklisted(shopId: Int, phone: String): Boolean {
        val sql = "SELECT 1 FROM phone_blacklist WHERE shop_id = ? AND phone_e164 = ? AND active = 1 LIMIT 1"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setString(2, phone.trim())
            val rs = stmt.executeQuery()
            return rs.next()
        }
    }

    /**
     * Checks if a phone number is blacklisted by ANY shop under the given owner (tenant-wide check).
     * This is the preferred check for inbound calls and SMS — a block in one shop blocks all shops
     * under the same tenant.
     */
    fun isPhoneBlacklistedByOwner(ownerId: Int, phone: String): Boolean {
        val sql = """
            SELECT 1 FROM phone_blacklist pb
            JOIN shops s ON s.id = pb.shop_id
            WHERE s.owner_id = ? AND pb.phone_e164 = ? AND pb.active = 1
            LIMIT 1
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, ownerId)
            stmt.setString(2, phone.trim())
            val rs = stmt.executeQuery()
            return rs.next()
        }
    }

    /**
     * The single question the call and SMS paths ask: is this caller blocked for the tenant that
     * owns [shopId]?
     *
     * Centralised so there is exactly one answer. The two call sites each used to inline their own
     * owner-resolve-else-per-shop branch, which is how a per-shop fallback could linger unnoticed.
     */
    fun isPhoneBlockedForShop(shopId: Int, phone: String): Boolean {
        if (phone.isBlank()) return false
        val ownerId = getOwnerIdForShop(shopId)
        if (ownerId != null) return isPhoneBlacklistedByOwner(ownerId, phone)
        // Could not determine the tenant. That is INCONCLUSIVE, not "blocked" — and the action
        // this authorises is destructive: cause 21 on the caller and their SMS silently dropped.
        // So it fails closed in the safe direction (let the call through, raise the alarm) rather
        // than widening the reject to every tenant's blocks, which is what an earlier draft of
        // this function did. docs/recovery-code-rules.md §1-2.
        println(
            "[Blacklist] ALERT shop $shopId has no owner_id — cannot evaluate the blacklist, " +
                "ALLOWING the call. Fix the shop's owner_id; blocking is inoperative for this shop."
        )
        runCatching {
            recordReliabilityEvent(
                severity = "warn",
                category = "blacklist_owner_unresolved",
                shopId = shopId,
                message = "Shop $shopId has no owner_id, so number blocking cannot be evaluated " +
                    "for it. Calls and SMS from blocked numbers will get through on this shop's " +
                    "line until its owner_id is set.",
            )
        }
        return false
    }

    /**
     * Blocks [phone] for the whole tenant. Idempotent.
     *
     * Existing data has several rows for a few numbers (one per shop that blocked them), so this
     * reactivates EVERY row for that owner and phone, and inserts only when none exists. Paired
     * with [unblockPhoneForOwner] lifting every row, the two are now symmetric — which is the
     * actual fix, since enforcement has always asked "is there ANY active row".
     *
     * `created_at` is deliberately NOT touched on a re-block: it means "first blocked". Overwriting
     * it is what made 2026-10-16 unanswerable — a row's timestamp read four hours *after* the call
     * it supposedly governed. Transitions go to [BlacklistEvent] instead.
     */
    fun blockPhoneForOwner(
        ownerId: Int?,
        phone: String,
        reason: String?,
        actor: String?,
        fromShopId: Int,
    ): Boolean {
        val p = phone.trim()
        if (p.isBlank()) return false
        val now = System.currentTimeMillis()

        // Scoped through `shops`, the SAME key enforcement uses. Keying writes on
        // phone_blacklist.owner_id instead would give two keys that can drift apart, and a row
        // whose stored owner no longer matches its shop's owner would be enforced (the check joins
        // shops) while being invisible to the list and immune to removal — a block with no way out.
        // owner_id is still written, as provenance and to heal any drift.
        val reactivated = if (ownerId != null) {
            connection.prepareStatement(
                """
                UPDATE phone_blacklist
                   SET active = 1, deactivated_at = NULL, reason = COALESCE(?, reason), owner_id = ?
                 WHERE phone_e164 = ?
                   AND shop_id IN (SELECT id FROM shops WHERE owner_id = ?)
                """.trimIndent()
            ).use { stmt ->
                stmt.setString(1, reason)
                stmt.setInt(2, ownerId)
                stmt.setString(3, p)
                stmt.setInt(4, ownerId)
                stmt.executeUpdate()
            }
        } else 0

        if (reactivated == 0) {
            connection.prepareStatement(
                """
                INSERT INTO phone_blacklist (shop_id, phone_e164, reason, created_at, active, owner_id)
                VALUES (?, ?, ?, ?, 1, ?)
                ON CONFLICT(shop_id, phone_e164)
                  DO UPDATE SET active = 1, deactivated_at = NULL, reason = excluded.reason,
                                owner_id = excluded.owner_id
                """.trimIndent()
            ).use { stmt ->
                stmt.setInt(1, fromShopId)
                stmt.setString(2, p)
                stmt.setString(3, reason)
                stmt.setLong(4, now)
                if (ownerId != null) stmt.setInt(5, ownerId) else stmt.setNull(5, java.sql.Types.INTEGER)
                stmt.executeUpdate()
            }
        }
        recordBlacklistEvent(ownerId, p, "block", actor, fromShopId, reason, now)
        return true
    }

    /**
     * Lifts the block on [phone] across the whole tenant. Returns how many rows were lifted.
     *
     * This is the half that was broken. Removal deactivated ONE row while enforcement asked "is
     * there ANY active row for this owner", so unblocking at one shop left the caller blocked by
     * another shop's row — and the app could not show it, because its list was per shop. Two
     * numbers were in exactly that state on 2026-10-16.
     */
    fun unblockPhoneForOwner(ownerId: Int?, phone: String, actor: String?): Int {
        val p = phone.trim()
        if (p.isBlank()) return 0
        val now = System.currentTimeMillis()
        if (ownerId == null) {
            println("[Blacklist] WARN unblocking ${maskForLog(p)} without an owner — lifting every tenant's row")
        }
        // Scoped through `shops` to match enforcement exactly: anything the join would reject on
        // must be reachable here, or a block becomes impossible to lift.
        val sql = if (ownerId != null) {
            """
            UPDATE phone_blacklist SET active = 0, deactivated_at = ?
             WHERE phone_e164 = ? AND active = 1
               AND shop_id IN (SELECT id FROM shops WHERE owner_id = ?)
            """.trimIndent()
        } else {
            "UPDATE phone_blacklist SET active = 0, deactivated_at = ? WHERE phone_e164 = ? AND active = 1"
        }
        val lifted = connection.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, now)
            stmt.setString(2, p)
            if (ownerId != null) stmt.setInt(3, ownerId)
            stmt.executeUpdate()
        }
        if (lifted > 0) recordBlacklistEvent(ownerId, p, "unblock", actor, null, null, now)
        return lifted
    }

    /** Records one transition. Never throws: losing history must not fail the block itself. */
    private fun recordBlacklistEvent(
        ownerId: Int?,
        phone: String,
        action: String,
        actor: String?,
        shopId: Int?,
        reason: String?,
        at: Long,
    ) {
        runCatching {
            connection.prepareStatement(
                """
                INSERT INTO phone_blacklist_event (owner_id, phone_e164, action, actor, shop_id, reason, at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { stmt ->
                if (ownerId != null) stmt.setInt(1, ownerId) else stmt.setNull(1, java.sql.Types.INTEGER)
                stmt.setString(2, phone)
                stmt.setString(3, action)
                stmt.setString(4, actor)
                if (shopId != null) stmt.setInt(5, shopId) else stmt.setNull(5, java.sql.Types.INTEGER)
                stmt.setString(6, reason)
                stmt.setLong(7, at)
                stmt.executeUpdate()
            }
        }.onFailure {
            println("[Blacklist] WARN could not record '$action' for ${maskForLog(phone)}: ${it.message}")
        }
    }

    private fun maskForLog(phone: String): String =
        if (phone.length > 6) phone.take(3) + "XXXX" + phone.takeLast(2) else "***"

    /** Every recorded block/unblock for [phone], newest first. */
    fun getBlacklistHistory(phone: String, limit: Int = 50): List<BlacklistEvent> {
        if (phone.isBlank()) return emptyList()
        connection.prepareStatement(
            """
            SELECT id, phone_e164, action, actor, shop_id, reason, at
              FROM phone_blacklist_event
             WHERE phone_e164 = ? ORDER BY at DESC, id DESC LIMIT ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setString(1, phone.trim())
            stmt.setInt(2, limit)
            val rs = stmt.executeQuery()
            val out = mutableListOf<BlacklistEvent>()
            while (rs.next()) {
                out += BlacklistEvent(
                    id = rs.getInt("id"),
                    phoneE164 = rs.getString("phone_e164"),
                    action = rs.getString("action"),
                    actor = rs.getString("actor"),
                    shopId = rs.getInt("shop_id").takeIf { !rs.wasNull() },
                    reason = rs.getString("reason"),
                    at = rs.getLong("at"),
                )
            }
            return out
        }
    }

    /**
     * Was [phone] blocked at [instantMs]?
     *
     * **null means "cannot tell"** — distinct from false — because history only exists from the
     * moment this table was added. Answering "no" from missing history is exactly the mistake that
     * wasted an afternoon on 2026-10-16, so the unknown is explicit and callers must handle it.
     */
    fun wasPhoneBlockedAt(phone: String, instantMs: Long): Boolean? {
        if (phone.isBlank()) return null
        connection.prepareStatement(
            """
            SELECT action FROM phone_blacklist_event
             WHERE phone_e164 = ? AND at <= ? ORDER BY at DESC, id DESC LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setString(1, phone.trim())
            stmt.setLong(2, instantMs)
            val rs = stmt.executeQuery()
            if (rs.next()) return rs.getString("action") == "block"
        }
        return null   // nothing recorded at or before that instant
    }

    /**
     * Tenant-wide list, one entry per number — the same list for every shop of that owner.
     *
     * Scoped through `shops`, the same key enforcement uses, so anything that would be rejected on
     * a call is listed here and can therefore be removed. Keying this on phone_blacklist.owner_id
     * would let a row with a drifted owner be enforced yet absent from this list.
     */
    fun listBlacklistForOwner(ownerId: Int): List<BlacklistEntry> {
        connection.prepareStatement(
            """
            SELECT MIN(pb.id) AS id, MIN(pb.shop_id) AS shop_id, pb.phone_e164,
                   MAX(pb.reason) AS reason, MIN(pb.created_at) AS created_at
              FROM phone_blacklist pb
              JOIN shops s ON s.id = pb.shop_id
             WHERE s.owner_id = ? AND pb.active = 1
             GROUP BY pb.phone_e164
             ORDER BY created_at DESC
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, ownerId)
            val rs = stmt.executeQuery()
            val out = mutableListOf<BlacklistEntry>()
            while (rs.next()) {
                out += BlacklistEntry(
                    id = rs.getInt("id"),
                    shopId = rs.getInt("shop_id"),
                    phoneE164 = rs.getString("phone_e164"),
                    reason = rs.getString("reason"),
                    createdAt = rs.getLong("created_at"),
                    active = true,
                )
            }
            return out
        }
    }

    /**
     * What the app asks for. It still passes a shop id, but the answer is the tenant's list, so
     * every shop shows the same blocks and a block made anywhere is visible — and removable —
     * everywhere.
     */
    fun listBlacklist(shopId: Int): List<BlacklistEntry> {
        val ownerId = getOwnerIdForShop(shopId) ?: return emptyList()
        return listBlacklistForOwner(ownerId)
    }

    /** Back-compat wrapper: blocks for the tenant owning [shopId]. Returns the active row's id. */
    fun addBlacklistEntry(shopId: Int, phone: String, reason: String?): Int {
        blockPhoneForOwner(getOwnerIdForShop(shopId), phone, reason, "shop:$shopId", shopId)
        connection.prepareStatement(
            "SELECT MIN(id) AS id FROM phone_blacklist WHERE phone_e164 = ? AND active = 1"
        ).use { stmt ->
            stmt.setString(1, phone.trim())
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt("id") else -1
        }
    }

    /** Back-compat wrapper: lifts the block tenant-wide, not just at [shopId]. */
    fun removeBlacklistEntry(shopId: Int, phone: String): Boolean =
        unblockPhoneForOwner(getOwnerIdForShop(shopId), phone, "shop:$shopId") > 0

    /**
     * Inserts a row in the **pre-2026-10-16 per-shop shape**: one row per shop that blocked the
     * number, each with its own id.
     *
     * This exists because that data is still in production — 207 active rows over 203 distinct
     * numbers, with 3 numbers holding rows at two or three shops. [blockPhoneForOwner] can no
     * longer create that shape (it collapses to one row per owner and phone), so without this the
     * tests for tenant-wide unblocking would pass trivially against single-row data and prove
     * nothing about the rows that actually caused the bug.
     */
    fun insertLegacyPerShopBlacklistRow(shopId: Int, ownerId: Int?, phone: String, createdAt: Long) {
        connection.prepareStatement(
            """
            INSERT INTO phone_blacklist (shop_id, phone_e164, reason, created_at, active, owner_id)
            VALUES (?, ?, NULL, ?, 1, ?)
            ON CONFLICT(shop_id, phone_e164) DO UPDATE SET active = 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setString(2, phone.trim())
            stmt.setLong(3, createdAt)
            if (ownerId != null) stmt.setInt(4, ownerId) else stmt.setNull(4, java.sql.Types.INTEGER)
            stmt.executeUpdate()
        }
    }

    /** How many blacklist rows exist for a number, active or not. Used to verify the data shape. */
    fun countBlacklistRows(phone: String, activeOnly: Boolean): Int {
        val sql = if (activeOnly) {
            "SELECT COUNT(*) AS n FROM phone_blacklist WHERE phone_e164 = ? AND active = 1"
        } else {
            "SELECT COUNT(*) AS n FROM phone_blacklist WHERE phone_e164 = ?"
        }
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, phone.trim())
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt("n") else 0
        }
    }

    /**
     * The newest row for [phone] under [ownerId], **active or not**, so callers can see whether a
     * block was lifted and when.
     *
     * [listBlacklistForOwner] is deliberately active-only, which left `deactivated_at` written but
     * never read — a column that exists only in writes is indistinguishable from one that does not
     * work, and a test asserting on it would pass against the data-class default.
     */
    fun getBlacklistRow(ownerId: Int, phone: String): BlacklistEntry? {
        if (phone.isBlank()) return null
        connection.prepareStatement(
            """
            SELECT pb.id, pb.shop_id, pb.phone_e164, pb.reason, pb.created_at, pb.active,
                   pb.deactivated_at
              FROM phone_blacklist pb
              JOIN shops s ON s.id = pb.shop_id
             WHERE s.owner_id = ? AND pb.phone_e164 = ?
             ORDER BY pb.active DESC, pb.id DESC LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, ownerId)
            stmt.setString(2, phone.trim())
            val rs = stmt.executeQuery()
            if (!rs.next()) return null
            return BlacklistEntry(
                id = rs.getInt("id"),
                shopId = rs.getInt("shop_id"),
                phoneE164 = rs.getString("phone_e164"),
                reason = rs.getString("reason"),
                createdAt = rs.getLong("created_at"),
                active = rs.getInt("active") != 0,
                deactivatedAt = rs.getLong("deactivated_at").takeIf { !rs.wasNull() },
            )
        }
    }

    /** The number a blacklist row refers to, so callers can lift it tenant-wide by phone. */
    fun getBlacklistPhoneForEntry(entryId: Int): String? {
        connection.prepareStatement("SELECT phone_e164 FROM phone_blacklist WHERE id = ?").use { stmt ->
            stmt.setInt(1, entryId)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getString("phone_e164") else null
        }
    }

    /**
     * Lifts the block that row [entryId] belongs to — for the whole tenant, not just that row.
     * The app deletes by id from a list it no longer scopes per shop, so this has to match.
     */
    fun removeBlacklistEntryById(entryId: Int): Boolean {
        var ownerId: Int? = null
        var phone: String? = null
        connection.prepareStatement(
            "SELECT owner_id, phone_e164 FROM phone_blacklist WHERE id = ?"
        ).use { stmt ->
            stmt.setInt(1, entryId)
            val rs = stmt.executeQuery()
            if (rs.next()) {
                ownerId = rs.getInt("owner_id").takeIf { !rs.wasNull() }
                phone = rs.getString("phone_e164")
            }
        }
        val p = phone ?: return false
        return unblockPhoneForOwner(ownerId, p, "entry:$entryId") > 0
    }

    // =========================================================================
    // Voice call log
    // =========================================================================

    /**
     * Returns true if there is already an active call in an operator-active state
     * for the given operator phone number (across ALL shops).
     *
     * The check is scoped by operator_phone so a shared operator can't be double-booked
     * from two different shops simultaneously.
     */
    fun isOperatorBusy(operatorPhone: String): Boolean {
        val sql = """
            SELECT 1 FROM voice_call
            WHERE operator_phone = ?
              AND is_active = 1
              AND state IN ('OPERATOR_WHISPER', 'BRIDGED_TO_OPERATOR')
            LIMIT 1
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, operatorPhone.trim())
            val rs = stmt.executeQuery()
            return rs.next()
        }
    }

    /**
     * Set or update the operator_phone for an existing call record.
     * Called just before entering the operator-whisper/bridge path.
     */
    fun setCallOperatorPhone(callId: Int, operatorPhone: String) {
        connection.prepareStatement("UPDATE voice_call SET operator_phone = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, operatorPhone.trim())
            stmt.setInt(2, callId)
            stmt.executeUpdate()
        }
    }

    /** Insert a new call log row immediately when the inbound call arrives. Returns the new row ID. */
    fun createInboundCallLog(shopId: Int, providerCallId: String, fromPhone: String, toPhone: String): Int {
        val sql = """
            INSERT INTO voice_call (shop_id, provider_call_id, from_phone, to_phone, state, outcome, is_active, started_at)
            VALUES (?, ?, ?, ?, 'INCOMING_CALL', 'IN_PROGRESS', 1, ?)
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setString(2, providerCallId)
            stmt.setString(3, fromPhone)
            stmt.setString(4, toPhone)
            stmt.setLong(5, System.currentTimeMillis())
            stmt.executeUpdate()
        }
        // An inbound call is activity for the caller (see insertSmsMessage for why it is hooked here).
        touchCustomerActivityByPhone(fromPhone)
        connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            return if (rs.next()) rs.getInt(1) else -1
        }
    }

    fun updateCallState(callId: Int, state: VoiceCallState, note: String? = null) {
        connection.prepareStatement("UPDATE voice_call SET state = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, state.name)
            stmt.setInt(2, callId)
            stmt.executeUpdate()
        }
        appendCallEvent(callId, state.name, note)
    }

    fun updateCallCustomer(callId: Int, customerId: Int?, customerType: String) {
        connection.prepareStatement("UPDATE voice_call SET customer_id = ?, customer_type = ? WHERE id = ?").use { stmt ->
            if (customerId != null) stmt.setInt(1, customerId) else stmt.setNull(1, java.sql.Types.INTEGER)
            stmt.setString(2, customerType)
            stmt.setInt(3, callId)
            stmt.executeUpdate()
        }
    }

    fun terminateCall(callId: Int, outcome: VoiceCallOutcome, note: String? = null) {
        val now = System.currentTimeMillis()
        connection.prepareStatement(
            "UPDATE voice_call SET is_active = 0, ended_at = ?, state = 'TERMINATED', outcome = ? WHERE id = ?"
        ).use { stmt ->
            stmt.setLong(1, now)
            stmt.setString(2, outcome.name)
            stmt.setInt(3, callId)
            stmt.executeUpdate()
        }
        appendCallEvent(callId, VoiceCallState.TERMINATED.name, note ?: outcome.name)
    }

    /**
     * Terminates active calls that may be stuck as `is_active=1`.
     *
     * Used as a robustness measure on backend startup, on new inbound call, and in scheduled cleanup.
     */
    fun terminateActiveCalls(
        shopId: Int? = null,
        olderThanMs: Long? = null,
        outcome: VoiceCallOutcome = VoiceCallOutcome.STALE,
        note: String? = null,
    ): Int {
        val now = System.currentTimeMillis()
        val cutoff = olderThanMs?.let { now - it }

        val sql = buildString {
            append("SELECT id FROM voice_call WHERE is_active = 1")
            if (shopId != null) append(" AND shop_id = ?")
            if (cutoff != null) append(" AND started_at < ?")
        }

        val ids = mutableListOf<Int>()
        connection.prepareStatement(sql).use { stmt ->
            var idx = 1
            if (shopId != null) stmt.setInt(idx++, shopId)
            if (cutoff != null) stmt.setLong(idx++, cutoff)
            val rs = stmt.executeQuery()
            while (rs.next()) ids += rs.getInt("id")
        }

        if (ids.isEmpty()) return 0
        ids.forEach { id -> terminateCall(id, outcome, note = note) }
        return ids.size
    }

    /**
     * Terminates any currently active calls for the same shop and caller phone.
     *
     * This protects against event gaps where a previous call never got marked inactive
     * (e.g. caller hung up while in menu / gather).
     */
    fun terminateActiveCallsFromPhone(
        shopId: Int,
        fromPhone: String,
        outcome: VoiceCallOutcome = VoiceCallOutcome.STALE,
        note: String? = null,
    ): Int {
        val phone = fromPhone.trim()
        if (phone.isBlank()) return 0

        val sql = "SELECT id FROM voice_call WHERE is_active = 1 AND shop_id = ? AND from_phone = ?"
        val ids = mutableListOf<Int>()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setString(2, phone)
            val rs = stmt.executeQuery()
            while (rs.next()) ids += rs.getInt("id")
        }
        if (ids.isEmpty()) return 0
        ids.forEach { id -> terminateCall(id, outcome, note = note ?: "same_caller_cleanup from=$phone") }
        return ids.size
    }

    fun linkBookingToCall(callId: Int, bookingId: Int) {
        connection.prepareStatement("UPDATE voice_call SET linked_booking_id = ? WHERE id = ?").use { stmt ->
            stmt.setInt(1, bookingId)
            stmt.setInt(2, callId)
            stmt.executeUpdate()
        }
        appendCallEvent(callId, "BOOKING_LINKED", "booking_id=$bookingId")
    }

    fun appendCallEvent(callId: Int, state: String, note: String? = null) {
        connection.prepareStatement(
            "INSERT INTO voice_call_event (call_id, state, note, created_at) VALUES (?, ?, ?, ?)"
        ).use { stmt ->
            stmt.setInt(1, callId)
            stmt.setString(2, state)
            stmt.setString(3, note)
            stmt.setLong(4, System.currentTimeMillis())
            stmt.executeUpdate()
        }
    }

    /** Shared SELECT fragment used by all voice call queries. */
    private val CALL_SELECT = """
        SELECT vc.id, vc.shop_id, vc.provider_call_id, vc.from_phone, vc.to_phone,
               vc.customer_type, vc.customer_id,
               c.name  AS customer_name,
               cs.name AS callapp_name,
               vc.state, vc.outcome, vc.is_active, vc.started_at, vc.ended_at,
               vc.linked_booking_id, vc.operator_phone,
               ${shopDisplayNameSql("sh")} AS shop_name,
               EXISTS (SELECT 1 FROM customers x WHERE x.phone = vc.from_phone AND x.starred_at IS NOT NULL
                           AND (+x.owner_id = (SELECT owner_id FROM shops WHERE id = vc.shop_id) OR x.owner_id IS NULL)) AS starred
        FROM voice_call vc
        LEFT JOIN shops sh        ON sh.id = vc.shop_id
        LEFT JOIN customers c     ON c.id  = vc.customer_id
        -- Screening via explicit customer_id first; otherwise one customer row by phone, the shop owner's row first; +owner_id keeps the lookup on the phone index
        LEFT JOIN customers cph   ON cph.id = COALESCE(
                          (SELECT MIN(x.id) FROM customers x WHERE x.phone = vc.from_phone
                              AND +x.owner_id = (SELECT owner_id FROM shops WHERE id = vc.shop_id)),
                          (SELECT MIN(x.id) FROM customers x WHERE x.phone = vc.from_phone))
        LEFT JOIN customer_callapp_screening cs
                                  ON cs.customer_id = COALESCE(vc.customer_id, cph.id) AND cs.found = 1
    """.trimIndent()

    fun getActiveCallsForShop(shopId: Int): List<VoiceCallRecord> {
        val sql = "$CALL_SELECT WHERE vc.shop_id = ? AND vc.is_active = 1 ORDER BY vc.started_at DESC"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            return buildCallRecordList(stmt.executeQuery())
        }
    }

    fun getRecentCallsForShop(shopId: Int, limit: Int = 50): List<VoiceCallRecord> {
        val sql = "$CALL_SELECT WHERE vc.shop_id = ? ORDER BY vc.started_at DESC LIMIT ?"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setInt(2, limit)
            return buildCallRecordList(stmt.executeQuery())
        }
    }

    fun getCallById(callId: Int): VoiceCallRecord? {
        val sql = "$CALL_SELECT WHERE vc.id = ?"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, callId)
            return buildCallRecordList(stmt.executeQuery()).firstOrNull()
        }
    }

    fun getCallByProviderCallId(providerCallId: String): VoiceCallRecord? {
        val sql = "$CALL_SELECT WHERE vc.provider_call_id = ?"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, providerCallId)
            return buildCallRecordList(stmt.executeQuery()).firstOrNull()
        }
    }

    fun getCallEvents(callId: Int): List<VoiceCallEvent> {
        val sql = "SELECT id, call_id, state, note, created_at FROM voice_call_event WHERE call_id = ? ORDER BY created_at ASC"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, callId)
            val rs = stmt.executeQuery()
            val result = mutableListOf<VoiceCallEvent>()
            while (rs.next()) {
                result += VoiceCallEvent(
                    id = rs.getInt("id"),
                    callId = rs.getInt("call_id"),
                    state = rs.getString("state"),
                    note = rs.getString("note"),
                    createdAt = rs.getLong("created_at"),
                )
            }
            return result
        }
    }

    private fun buildCallRecordList(rs: java.sql.ResultSet): List<VoiceCallRecord> {
        val result = mutableListOf<VoiceCallRecord>()
        while (rs.next()) {
            val customerName: String? = try {
                rs.getString("customer_name")?.trim()?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }

            val callappName: String? = try {
                rs.getString("callapp_name")?.trim()?.takeIf { it.isNotBlank() }
            } catch (_: Exception) { null }

            result += VoiceCallRecord(
                id = rs.getInt("id"),
                shopId = rs.getInt("shop_id"),
                providerCallId = rs.getString("provider_call_id"),
                fromPhone = rs.getString("from_phone"),
                toPhone = rs.getString("to_phone"),
                customerType = rs.getString("customer_type"),
                customerId = rs.getInt("customer_id").takeIf { !rs.wasNull() },
                customerName = customerName,
                callappName = callappName,
                state = rs.getString("state"),
                outcome = rs.getString("outcome"),
                isActive = rs.getInt("is_active") != 0,
                startedAt = rs.getLong("started_at"),
                endedAt = rs.getLong("ended_at").takeIf { !rs.wasNull() },
                linkedBookingId = rs.getInt("linked_booking_id").takeIf { !rs.wasNull() },
                operatorPhone = rs.getString("operator_phone"),
                shopName = rs.getString("shop_name")?.trim()?.takeIf { it.isNotBlank() },
                starred = rs.getInt("starred") != 0,
            )
        }
        return result
    }

    // === Shop opening hours ===

    fun getShopOpeningHours(shopId: Int): List<ShopOpeningHours> {
        val sql = "SELECT shop_id, day_of_week, open_minute, close_minute, closed FROM shop_opening_hours WHERE shop_id = ? ORDER BY day_of_week"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            val result = mutableListOf<ShopOpeningHours>()
            while (rs.next()) {
                result += ShopOpeningHours(
                    shopId = rs.getInt("shop_id"),
                    dayOfWeek = rs.getInt("day_of_week"),
                    openMinute = rs.getInt("open_minute"),
                    closeMinute = rs.getInt("close_minute"),
                    closed = rs.getInt("closed") != 0,
                )
            }
            return result
        }
    }

    fun ensureDefaultShopOpeningHours(shopId: Int) {
        // Only insert defaults if the shop has no rows yet.
        val existing = getShopOpeningHours(shopId)
        if (existing.isNotEmpty()) return

        // Default: Mon-Fri 09:00-17:00, Sat 10:00-14:00, Sun closed.
        val defaults = buildList {
            for (dow in 1..5) add(ShopOpeningHours(shopId, dow, 9 * 60, 17 * 60, closed = false))
            add(ShopOpeningHours(shopId, 6, 10 * 60, 14 * 60, closed = false))
            add(ShopOpeningHours(shopId, 7, 0, 0, closed = true))
        }
        upsertShopOpeningHours(defaults)
    }

    fun upsertShopOpeningHours(rows: List<ShopOpeningHours>) {
        if (rows.isEmpty()) return
        val sql = """
            INSERT INTO shop_opening_hours (shop_id, day_of_week, open_minute, close_minute, closed)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(shop_id, day_of_week) DO UPDATE SET
                open_minute = excluded.open_minute,
                close_minute = excluded.close_minute,
                closed = excluded.closed
        """.trimIndent()

        connection.prepareStatement(sql).use { stmt ->
            for (r in rows) {
                stmt.setInt(1, r.shopId)
                stmt.setInt(2, r.dayOfWeek)
                stmt.setInt(3, r.openMinute)
                stmt.setInt(4, r.closeMinute)
                stmt.setInt(5, if (r.closed) 1 else 0)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }

    /**
     * Returns the phone number of the manager assigned to the given shop.
     * Used as the operator contact number for call routing.
     */
    fun getManagerPhoneForShop(shopId: Int): String? {
        val sql = """
            SELECT m.phone
            FROM shops s
            JOIN managers m ON m.id = s.manager_id
            WHERE s.id = ?
            LIMIT 1
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getString("phone")?.trim()?.takeIf { it.isNotBlank() } else null
        }
    }

    // === DAO methods ===

    fun authenticateShop(username: String, password: String): Shop? {
        // Some deployments may have a shops table without username/password_hash columns.
        // In that case, shop login is simply unavailable (manager login still works).
        val stmt = try {
            connection.prepareStatement("SELECT * FROM shops WHERE username = ?")
        } catch (e: Exception) {
            println("authenticateShop: shops login not available (${e.message})")
            return null
        }
        stmt.use {
            val rs = try {
                stmt.setString(1, username)
                stmt.executeQuery()
            } catch (e: Exception) {
                println("authenticateShop: shops login not available (${e.message})")
                return null
            }
            if (rs.next()) {
                val hash = rs.getString("password_hash")
                if (BCrypt.checkpw(password, hash)) {
                    return Shop(
                        id = rs.getInt("id"),
                        name = rs.getString("name"),
                        address = rs.getString("address"),
                        directions = rs.getString("directions"),
                        managerId = rs.getInt("manager_id")
                    )
                }
            }
            return null
        }
    }

    fun authenticateManager(username: String, password: String): Manager? {
        connection.prepareStatement("SELECT * FROM managers WHERE username = ?").use { stmt ->
            stmt.setString(1, username)
            val rs = stmt.executeQuery()
            if (rs.next()) {
                val hash = rs.getString("password_hash")
                if (BCrypt.checkpw(password, hash)) {
                    return Manager(
                        id = rs.getInt("id"),
                        name = rs.getString("name"),
                        username = rs.getString("username"),
                        passwordHash = rs.getString("password_hash"),
                        phone = rs.getString("phone")
                    )
                }
            }
            return null
        }
    }


    // Booking

    fun getBookingTokenInfo(token: String): BookingTokenInfo? {
        val sql = """
        SELECT shop_id, customer_id, created_at, used
        FROM booking_links
        WHERE token = ?
    """.trimIndent()

        val now = Instant.now().epochSecond

        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, token)
            val rs = stmt.executeQuery()
            if (rs.next()) {
                val shopId = rs.getInt("shop_id")
                val customerId = rs.getInt("customer_id")
                val createdAt = rs.getLong("created_at")
                val used = rs.getInt("used")

                if ((used == 0) && (createdAt > (System.currentTimeMillis()-3600000)) )
                {
                    return BookingTokenInfo(shopId, customerId, token)
                }
                else
                {
                }
            }
        }

        return null
    }

    fun markBookingTokenUsed(token: String): Boolean {
        val sql = "UPDATE booking_links SET used = 1 WHERE token = ?"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, token)
            val updatedRows = stmt.executeUpdate()
            return updatedRows > 0
        }
    }

    fun deleteOldBookingTokens(olderThanMillis: Long = 3600_000) {
        val cutoff = System.currentTimeMillis() - olderThanMillis

        val sql = """
        DELETE FROM booking_links
        WHERE used = 1 OR created_at < ?
    """.trimIndent()

        connection.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, cutoff)
            stmt.executeUpdate()
        }
    }

    // ── One-time APK install tokens ───────────────────────────────────────

    data class InstallToken(
        val token: String,
        val apkFilename: String,
        val versionCode: Int,
        val versionName: String,
        val createdBy: String?,
        val createdAt: Long,
        val expiresAt: Long,
        val usedAt: Long?,
    ) {
        val isExpired: Boolean get() = System.currentTimeMillis() > expiresAt
        val isUsed: Boolean get() = usedAt != null
        val isValid: Boolean get() = !isExpired && !isUsed
    }

    /** Create a new one-time install token. Returns the raw token string. */
    fun createInstallToken(
        apkFilename: String,
        versionCode: Int,
        versionName: String,
        createdBy: String?,
        ttlMillis: Long = 30 * 60 * 1000L, // 30 minutes
    ): String {
        val token = java.security.SecureRandom().let { rng ->
            val bytes = ByteArray(24)
            rng.nextBytes(bytes)
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
        val now = System.currentTimeMillis()
        connection.prepareStatement(
            "INSERT INTO app_install_tokens (token, apk_filename, version_code, version_name, created_by, created_at, expires_at) VALUES (?,?,?,?,?,?,?)"
        ).use { stmt ->
            stmt.setString(1, token)
            stmt.setString(2, apkFilename)
            stmt.setInt(3, versionCode)
            stmt.setString(4, versionName)
            stmt.setString(5, createdBy)
            stmt.setLong(6, now)
            stmt.setLong(7, now + ttlMillis)
            stmt.executeUpdate()
        }
        return token
    }

    /** Look up a token. Returns null if not found. Caller checks isValid. */
    fun getInstallToken(token: String): InstallToken? {
        connection.prepareStatement(
            "SELECT token, apk_filename, version_code, version_name, created_by, created_at, expires_at, used_at FROM app_install_tokens WHERE token = ?"
        ).use { stmt ->
            stmt.setString(1, token)
            val rs = stmt.executeQuery()
            if (!rs.next()) return null
            return InstallToken(
                token = rs.getString("token"),
                apkFilename = rs.getString("apk_filename"),
                versionCode = rs.getInt("version_code"),
                versionName = rs.getString("version_name"),
                createdBy = rs.getString("created_by"),
                createdAt = rs.getLong("created_at"),
                expiresAt = rs.getLong("expires_at"),
                usedAt = rs.getLong("used_at").takeIf { it != 0L },
            )
        }
    }

    /** Mark a token as consumed. Returns false if it was already used or not found. */
    fun consumeInstallToken(token: String): Boolean {
        connection.prepareStatement(
            "UPDATE app_install_tokens SET used_at = ? WHERE token = ? AND used_at IS NULL"
        ).use { stmt ->
            stmt.setLong(1, System.currentTimeMillis())
            stmt.setString(2, token)
            return stmt.executeUpdate() == 1
        }
    }

    /** Delete expired + used tokens older than given threshold. */
    fun deleteOldInstallTokens(olderThanMillis: Long = 24 * 3600_000L) {
        val cutoff = System.currentTimeMillis() - olderThanMillis
        connection.prepareStatement(
            "DELETE FROM app_install_tokens WHERE used_at IS NOT NULL OR expires_at < ?"
        ).use { stmt ->
            stmt.setLong(1, cutoff)
            stmt.executeUpdate()
        }
    }

    fun generateBookingToken(customerId: Int, shopId: Int, phone: String): String {
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        val createdAt = System.currentTimeMillis()

        connection.prepareStatement(
            "INSERT INTO booking_links (token, phone, customer_id, shop_id, created_at) VALUES (?, ?, ?, ?, ?)"
        ).use { stmt ->
            stmt.setString(1, token)
            stmt.setString(2, phone)
            stmt.setInt(3, customerId)
            stmt.setInt(4, shopId)
            stmt.setLong(5, createdAt)
            stmt.executeUpdate()
        }

        return token
    }

    fun getCustomerById(id: Int): Customer? {
        val sql = """
            SELECT c.id, c.phone, c.name, c.status, c.payment, c.language,
                   c.starred_at,
                   s.name AS callapp_name
            FROM customers c
            LEFT JOIN customer_callapp_screening s ON s.customer_id = c.id AND s.found = 1
            WHERE c.id = ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, id)
            val rs = stmt.executeQuery()
            if (!rs.next()) return null
            return Customer(
                id       = rs.getInt("id"),
                phone    = rs.getString("phone"),
                name     = rs.getString("name"),
                status   = rs.getString("status"),
                payment  = rs.getInt("payment"),
                language = rs.getInt("language"),
                callappName = rs.getString("callapp_name")?.trim()?.takeIf { it.isNotBlank() },
                starred  = rs.getLong("starred_at").let { v -> !rs.wasNull() && v > 0 },
            )
        }
    }


    fun getCustomerIdByPhone(phone: String): Int? {
        connection.prepareStatement("SELECT id FROM customers WHERE phone = ?").use { stmt ->
            stmt.setString(1, phone)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt("id") else null
        }
    }

    /**
     * Creates the stub customer for an unknown number. The owner is taken from [shopId], the shop
     * that had the contact; with no shop, or a shop without an owner, the owner stays empty.
     */
    fun insertNewCustomer(phone: String, shopId: Int? = null): Int {
        val ownerId = shopId?.let { getOwnerIdForShop(it) }
        connection.prepareStatement(
            "INSERT INTO customers (phone, status, name, payment, language, owner_id) VALUES (?, 'New', 'NoName', 0, 0, ?)"
        ).use { insertStmt ->
            insertStmt.setString(1, phone)
            if (ownerId != null) insertStmt.setInt(2, ownerId) else insertStmt.setNull(2, java.sql.Types.INTEGER)
            insertStmt.executeUpdate()
        }

        // Retrieve last inserted row ID (works in SQLite)
        connection.createStatement().use { idStmt ->
            val rs = idStmt.executeQuery("SELECT last_insert_rowid()")
            return if (rs.next()) rs.getInt(1) else throw Exception("Failed to retrieve new customer ID")
        }
    }

    /**
     * The customer with [phone] inside one owner. A row with no owner yet also matches, so the
     * startup step that fills in missing owners does not leave a duplicate behind.
     */
    fun getCustomerIdByPhoneForOwner(phone: String, ownerId: Int): Int? {
        connection.prepareStatement(
            "SELECT id FROM customers WHERE phone = ? AND (owner_id = ? OR owner_id IS NULL) " +
                "ORDER BY (owner_id IS NULL), id LIMIT 1"
        ).use { stmt ->
            stmt.setString(1, phone)
            stmt.setInt(2, ownerId)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt(1) else null
        }
    }

    /**
     * Finds the customer for [phone] or creates it. With a [shopId] the search stays inside that
     * shop's owner, so two owners can each have a customer with the same number.
     */
    fun ensureCustomerByPhone(phone: String, shopId: Int? = null): Int {
        val ownerId = shopId?.let { getOwnerIdForShop(it) }
        val existing = if (ownerId != null) getCustomerIdByPhoneForOwner(phone, ownerId) else getCustomerIdByPhone(phone)
        return existing ?: insertNewCustomer(phone, shopId)
    }

    /**
     * Creates a customer the manager entered deliberately (a walk-in), as opposed to the stub
     * [insertNewCustomer] makes for an unknown caller.
     *
     * Differs from the stub in three ways that matter: a real name instead of 'NoName', a status
     * that is NOT 'New' (that value marks an auto-created stub and gates SMS booking), and
     * [ownerId] actually set — the stub path leaves it NULL despite the column and
     * idx_customers_owner existing.
     *
     * Returns the new customer id. Callers must check [getCustomerIdByPhone] first if they want
     * upsert behaviour; this always inserts.
     */
    fun createCustomer(
        phone: String,
        name: String,
        status: String = "Regular",
        payment: Int = 0,
        language: Int = 0,
        ownerId: Int? = null,
    ): Int {
        connection.prepareStatement(
            "INSERT INTO customers (phone, name, status, payment, language, owner_id) VALUES (?, ?, ?, ?, ?, ?)"
        ).use { stmt ->
            stmt.setString(1, phone.trim())
            stmt.setString(2, name.trim())
            stmt.setString(3, status.trim().ifBlank { "Regular" })
            stmt.setInt(4, payment)
            stmt.setInt(5, language)
            if (ownerId != null && ownerId > 0) stmt.setInt(6, ownerId) else stmt.setNull(6, java.sql.Types.INTEGER)
            stmt.executeUpdate()
        }
        connection.createStatement().use { idStmt ->
            val rs = idStmt.executeQuery("SELECT last_insert_rowid()")
            return if (rs.next()) rs.getInt(1) else error("Failed to retrieve new customer id")
        }
    }

    fun updateCustomerName(customerId: Int, name: String) {
        connection.prepareStatement("UPDATE customers SET name = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, name.trim())
            stmt.setInt(2, customerId)
            stmt.executeUpdate()
        }
    }

    /** True if [shopId] has any SMS or call with [phone]: the proof a manager of that shop may act on it. */
    fun shopHasContactWith(shopId: Int, phone: String): Boolean {
        val sql = """
            SELECT 1 WHERE EXISTS (SELECT 1 FROM sms_message WHERE shop_id = ? AND counterparty_phone = ?)
                        OR EXISTS (SELECT 1 FROM voice_call  WHERE shop_id = ? AND from_phone = ?)
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId); stmt.setString(2, phone)
            stmt.setInt(3, shopId); stmt.setString(4, phone)
            return stmt.executeQuery().next()
        }
    }

    /**
     * Current star state for [phone]; false when the number has no customer row. With a [shopId]
     * only the customer rows of that shop's owner count.
     */
    fun isCustomerStarredByPhone(phone: String, shopId: Int? = null): Boolean {
        val ownerId = shopId?.let { getOwnerIdForShop(it) }
        val ownerClause = if (ownerId != null) " AND (owner_id = ? OR owner_id IS NULL)" else ""
        connection.prepareStatement(
            "SELECT 1 FROM customers WHERE phone = ? AND starred_at IS NOT NULL$ownerClause LIMIT 1"
        ).use { stmt ->
            stmt.setString(1, phone)
            if (ownerId != null) stmt.setInt(2, ownerId)
            return stmt.executeQuery().next()
        }
    }

    /**
     * Stars or un-stars the customer with [phone], creating the customer row if the number has
     * none yet. With a [shopId] only the customer rows of that shop's owner change. Returns the customer id.
     */
    fun setCustomerStarredByPhone(phone: String, starred: Boolean, shopId: Int? = null): Int {
        val id = ensureCustomerByPhone(phone, shopId)
        val ownerId = shopId?.let { getOwnerIdForShop(it) }
        // By phone, not id: every row of this phone within the owner gets the same star.
        val ownerClause = if (ownerId != null) " AND (owner_id = ? OR owner_id IS NULL)" else ""
        connection.prepareStatement("UPDATE customers SET starred_at = ? WHERE phone = ?$ownerClause").use { stmt ->
            if (starred) stmt.setLong(1, System.currentTimeMillis()) else stmt.setNull(1, java.sql.Types.INTEGER)
            stmt.setString(2, phone)
            if (ownerId != null) stmt.setInt(3, ownerId)
            stmt.executeUpdate()
        }
        return id
    }

    /**
     * Update all editable customer fields except phone and DB id.
     * Called from the manager app customer-detail edit dialog.
     */
    fun updateCustomerEditable(customerId: Int, name: String, status: String, payment: Int, language: Int) {
        connection.prepareStatement(
            "UPDATE customers SET name = ?, status = ?, payment = ?, language = ? WHERE id = ?"
        ).use { stmt ->
            stmt.setString(1, name.trim())
            stmt.setString(2, status.trim().ifBlank { "New" })
            stmt.setInt(3, payment)
            stmt.setInt(4, language)
            stmt.setInt(5, customerId)
            stmt.executeUpdate()
        }
    }

    /**
     * Update both name and phone for a customer. Used from the web admin customer edit page.
     */
    fun updateCustomer(customerId: Int, name: String, phone: String) {
        connection.prepareStatement("UPDATE customers SET name = ?, phone = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, name.trim())
            stmt.setString(2, phone.trim())
            stmt.setInt(3, customerId)
            stmt.executeUpdate()
        }
    }

    /**
     * List all customers, optionally filtered by a name/phone search string.
     * Results are ordered newest first (by id desc).
     */
    fun getAllCustomers(search: String? = null): List<Customer> {
        val sql = if (search.isNullOrBlank()) {
            """
            SELECT c.id, c.phone, c.name, c.status, c.payment, c.language, s.name AS callapp_name
            FROM customers c
            LEFT JOIN customer_callapp_screening s ON s.customer_id = c.id AND s.found = 1
            ORDER BY c.id DESC
            """.trimIndent()
        } else {
            """
            SELECT c.id, c.phone, c.name, c.status, c.payment, c.language, s.name AS callapp_name
            FROM customers c
            LEFT JOIN customer_callapp_screening s ON s.customer_id = c.id AND s.found = 1
            WHERE c.phone LIKE ? OR c.name LIKE ?
            ORDER BY c.id DESC
            """.trimIndent()
        }
        connection.prepareStatement(sql).use { stmt ->
            if (!search.isNullOrBlank()) {
                val pattern = "%${search.trim()}%"
                stmt.setString(1, pattern)
                stmt.setString(2, pattern)
            }
            val rs = stmt.executeQuery()
            val customers = mutableListOf<Customer>()
            while (rs.next()) {
                customers += Customer(
                    id          = rs.getInt("id"),
                    phone       = rs.getString("phone") ?: "",
                    name        = rs.getString("name") ?: "",
                    status      = rs.getString("status") ?: "",
                    payment     = rs.getInt("payment"),
                    language    = rs.getInt("language"),
                    callappName = rs.getString("callapp_name")?.trim()?.takeIf { it.isNotBlank() },
                )
            }
            rs.close()
            return customers
        }
    }

    /**
     * Update name, phone, status, payment and language for a customer.
     * Used from the web admin customer edit page.
     */
    fun updateCustomerFull(id: Int, name: String, phone: String, status: String, payment: Int = 0, language: Int = 0) {
        connection.prepareStatement(
            "UPDATE customers SET name = ?, phone = ?, status = ?, payment = ?, language = ? WHERE id = ?"
        ).use { stmt ->
            stmt.setString(1, name.trim())
            stmt.setString(2, phone.trim())
            stmt.setString(3, status.trim().ifBlank { "New" })
            stmt.setInt(4, payment)
            stmt.setInt(5, language)
            stmt.setInt(6, id)
            stmt.executeUpdate()
        }
    }

    /**
     * Hard-delete a customer row. Also removes linked blacklist entries.
     * Does NOT delete appointments (those remain for historical records).
     */
    fun deleteCustomer(id: Int): Boolean {
        // Soft-remove any blacklist entries for this customer's phone (best-effort).
        // Routed through unblockPhoneForOwner so this lift is recorded like any other: deleting a
        // customer silently un-blocks them, and that transition has to be visible in the history.
        // Scoped to the customer's own tenant — an unscoped lift would clear another tenant's
        // block on the same number as a side effect of deleting our customer.
        getCustomerById(id)?.let { c ->
            c.phone.trim().takeIf { it.isNotBlank() }?.let { phone ->
                unblockPhoneForOwner(
                    ownerId = getOwnerIdForCustomer(id),
                    phone = phone,
                    actor = "customer-delete:$id",
                )
            }
        }
        connection.prepareStatement("DELETE FROM customers WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            return stmt.executeUpdate() > 0
        }
    }

    /**
     * Returns a list of (shopId, shopName) pairs for every shop that has this phone blacklisted.
     * Empty list means the phone is not blacklisted anywhere.
     */
    fun getBlacklistShopsForPhone(phone: String): List<Pair<Int, String>> {
        if (phone.isBlank()) return emptyList()
        val sql = """
            SELECT pb.shop_id, COALESCE(s.name, 'Shop #' || pb.shop_id) AS shop_name
            FROM phone_blacklist pb
            LEFT JOIN shops s ON s.id = pb.shop_id
            WHERE pb.phone_e164 = ? AND pb.active = 1
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, phone.trim())
            val rs = stmt.executeQuery()
            val result = mutableListOf<Pair<Int, String>>()
            while (rs.next()) result += rs.getInt("shop_id") to rs.getString("shop_name")
            return result
        }
    }

    /**
     * Count the number of appointments for a given customer (across all shops).
     */
    fun getAppointmentCountForCustomer(customerId: Int): Int {
        connection.prepareStatement("SELECT COUNT(*) FROM appointments WHERE customer_id = ?").use { stmt ->
            stmt.setInt(1, customerId)
            val rs = stmt.executeQuery()
            val count = if (rs.next()) rs.getInt(1) else 0
            rs.close()
            return count
        }
    }

    fun getAppointmentsForCustomer(customerId: Int, shopId: Int? = null): List<AppointmentWithServices> {
        val sql = if (shopId != null) {
            "SELECT * FROM appointments WHERE customer_id = ? AND shop_id = ? ORDER BY date_time DESC"
        } else {
            "SELECT * FROM appointments WHERE customer_id = ? ORDER BY date_time DESC"
        }

        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, customerId)
            if (shopId != null) stmt.setInt(2, shopId)
            val rs = stmt.executeQuery()
            val appointments = mutableListOf<AppointmentWithServices>()
            while (rs.next()) {
                val appointmentId = rs.getInt("id")
                val services = getServicesForAppointment(appointmentId)
                appointments += AppointmentWithServices(
                    id = appointmentId,
                    employeeId = rs.getInt("employee_id"),
                    shopId = rs.getInt("shop_id"),
                    dateTime = rs.getLong("date_time"),
                    duration = rs.getInt("duration"),
                    price = rs.getDouble("price"),
                    services = services,
                    customer = getCustomerById(rs.getInt("customer_id")),
                    employee = getEmployeeById(rs.getInt("employee_id")),
                    status = try { rs.getString("status") ?: "Waiting" } catch (_: Exception) { "Waiting" },
                    ongoingStartedAt = try { rs.getLong("ongoing_started_at").takeIf { !rs.wasNull() } } catch (_: Exception) { null },
                    completedAt = try { rs.getLong("completed_at").takeIf { !rs.wasNull() } } catch (_: Exception) { null },
                    actualDurationMinutes = try { rs.getInt("actual_duration_minutes").takeIf { !rs.wasNull() } } catch (_: Exception) { null },
                )
            }
            rs.close()
            return appointments
        }
    }




    // Add a new appointment with placeholder price (to be updated later)
    fun addAppointment(employeeId: Int, shopId: Int, customerId: Int, dateTime: Long, duration: Int): Int {
        val appointmentId = connection.prepareStatement(
            "INSERT INTO appointments (employee_id, shop_id, customer_id, date_time, duration, price, status) VALUES (?, ?, ?, ?, ?, ?, 'Waiting')"
        ).use { stmt ->
            stmt.setInt(1, employeeId)
            stmt.setInt(2, shopId)
            stmt.setInt(3, customerId)
            stmt.setLong(4, dateTime)
            stmt.setInt(5, duration)
            stmt.setDouble(6, 0.0)
            stmt.executeUpdate()
            connection.prepareStatement("SELECT last_insert_rowid() AS id").use { query ->
                val rs = query.executeQuery()
                if (rs.next()) rs.getInt("id") else -1
            }
        }

        // A booking is activity, even one entered on the customer's behalf.
        touchCustomerActivity(customerId)

        return appointmentId
    }

    // Add services to an appointment and update total price
    fun addServicesToAppointment(appointmentId: Int, serviceIds: List<Int>) {
        var totalPrice = 0.0
        connection.prepareStatement(
            "INSERT INTO appointment_services (appointment_id, service_id) VALUES (?, ?)"
        ).use { insertStmt ->
            for (serviceId in serviceIds) {
                insertStmt.setInt(1, appointmentId)
                insertStmt.setInt(2, serviceId)
                insertStmt.addBatch()

                // Look up service price
                connection.prepareStatement("SELECT price FROM services WHERE id = ?").use { priceStmt ->
                    priceStmt.setInt(1, serviceId)
                    val rs = priceStmt.executeQuery()
                    if (rs.next()) {
                        totalPrice += rs.getDouble("price")
                    }
                }
            }
            insertStmt.executeBatch()
        }

        // Update appointment price
        connection.prepareStatement("UPDATE appointments SET price = ? WHERE id = ?").use { updateStmt ->
            updateStmt.setDouble(1, totalPrice)
            updateStmt.setInt(2, appointmentId)
            updateStmt.executeUpdate()
        }
    }

    private fun <T> inTransaction(block: () -> T): T {
        val prevAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            val res = block()
            connection.commit()
            return res
        } catch (e: Exception) {
            runCatching { connection.rollback() }
            throw e
        } finally {
            connection.autoCommit = prevAutoCommit
        }
    }

    /**
     * Creates multiple appointments at the same start time. Each therapist (employee) may have
     * different services (and thus duration). Inserts are done in a DB transaction.
     */
    fun createAppointmentsSameTime(
        shopId: Int,
        customerId: Int,
        dateTimeMillis: Long,
        blocks: List<Pair<Int, List<Int>>>,
        overrideDurationMinutes: Int? = null,
    ): List<Int> {
        require(blocks.isNotEmpty()) { "No therapist blocks" }

        // Enforce availability upfront (fail fast)
        val unavailable = blocks.firstOrNull { (employeeId, _) -> !isEmployeeAvailable(shopId = shopId, employeeId = employeeId) }
        if (unavailable != null) {
            throw IllegalStateException("Employee unavailable for employeeId=${unavailable.first}")
        }

        return inTransaction {
            val appointmentIds = mutableListOf<Int>()

            // Therapists work in parallel starting at the same time.
            // The effective calendar block duration should therefore be the MAX duration across all therapists.
            // Otherwise a shorter therapist could be double-booked midway through a longer multi booking.
            val perTherapistDurations: List<Int> = blocks.map { (employeeId, serviceIds) ->
                require(employeeId > 0) { "Invalid employeeId" }
                require(serviceIds.isNotEmpty()) { "Missing services for employeeId=$employeeId" }
                val d = serviceIds.mapNotNull { getServiceById(it)?.duration }.sum()
                if (d <= 0) throw IllegalArgumentException("Invalid service durations for employeeId=$employeeId")
                d
            }
            val computedMaxDuration = perTherapistDurations.maxOrNull() ?: 0
            val maxDuration = maxOf(
                computedMaxDuration,
                overrideDurationMinutes?.takeIf { it > 0 } ?: 0,
            )
            if (maxDuration <= 0) {
                throw IllegalArgumentException("Invalid max duration")
            }

            for ((employeeId, serviceIds) in blocks) {
                // Enforce availability inside transaction too
                if (!isEmployeeAvailable(shopId = shopId, employeeId = employeeId)) {
                    throw IllegalStateException("Employee unavailable for employeeId=$employeeId")
                }
                // Check for overlapping appointments before booking (use maxDuration for the shared block)
                if (isAppointmentOverlapping(employeeId, dateTimeMillis, maxDuration)) {
                    throw IllegalStateException("Overlapping appointment for employeeId=$employeeId")
                }

                // Store appointment duration as the shared block duration (maxDuration)
                val appointmentId = addAppointment(employeeId, shopId, customerId, dateTimeMillis, maxDuration)
                if (appointmentId == -1) {
                    throw IllegalStateException("Failed to create appointment for employeeId=$employeeId")
                }

                addServicesToAppointment(appointmentId, serviceIds)
                appointmentIds += appointmentId
            }

            appointmentIds
        }
    }

    /**
     * Overrides the computed appointment price (e.g. for special offers).
     *
     * NOTE: This writes directly to `appointments.price`.
     */
    /**
     * Updates only the appointment start time and duration — used when a treatment is started
     * to record the actual arrival time and any adjusted duration.
     * Does NOT touch status, price, or any other field.
     */
    fun updateAppointmentStartTime(appointmentId: Int, dateTimeMillis: Long, duration: Int) {
        connection.prepareStatement(
            "UPDATE appointments SET date_time = ?, duration = ? WHERE id = ?"
        ).use { stmt ->
            stmt.setLong(1, dateTimeMillis)
            stmt.setInt(2, duration)
            stmt.setInt(3, appointmentId)
            stmt.executeUpdate()
        }
    }

    fun updateAppointmentPrice(appointmentId: Int, price: Double) {
        connection.prepareStatement("UPDATE appointments SET price = ? WHERE id = ?").use { updateStmt ->
            updateStmt.setDouble(1, price)
            updateStmt.setInt(2, appointmentId)
            updateStmt.executeUpdate()
        }
    }

    fun isAppointmentOverlapping(employeeId: Int, startMillis: Long, durationMinutes: Int): Boolean {
        val endMillis = startMillis + durationMinutes * 60 * 1000L
        // Query to check if any existing appointment for the employee overlaps with [startMillis, endMillis)
        val sql = """
        SELECT COUNT(*) FROM appointments 
        WHERE employee_id = ? 
          AND date_time < ? 
          AND (date_time + (duration + 5) * 60000) > ?
    """
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, employeeId)
            stmt.setLong(2, endMillis)
            stmt.setLong(3, startMillis)
            val rs = stmt.executeQuery()
            val count = if (rs.next()) rs.getInt(1) else 0
            return count > 0
        }
    }


    // Fetch all appointments
    fun getAllAppointments(): List<Appointment> {
        connection.prepareStatement("SELECT * FROM appointments").use { stmt ->
            val rs = stmt.executeQuery()
            val appointments = mutableListOf<Appointment>()
            while (rs.next()) {
                appointments.add(
                    Appointment(
                        id = rs.getInt("id"),
                        employeeId = rs.getInt("employee_id"),
                        shopId = rs.getInt("shop_id"),
                        dateTime = rs.getLong("date_time"),
                        duration = rs.getInt("duration"),
                        price = rs.getDouble("price")
                    )
                )
            }
            return appointments
        }
    }

    fun getAppointmentById(id: Int): Appointment? {
        connection.prepareStatement("SELECT * FROM appointments WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            val rs = stmt.executeQuery()
            if (!rs.next()) return null
            return Appointment(
                id = rs.getInt("id"),
                employeeId = rs.getInt("employee_id"),
                shopId = rs.getInt("shop_id"),
                dateTime = rs.getLong("date_time"),
                duration = rs.getInt("duration"),
                price = rs.getDouble("price")
            )
        }
    }


    /**
     * Convenience helper for features that need to contact the customer (e.g. voice call).
     *
     * NOTE: The [Appointment] model currently does not expose customer_id, so this method returns
     * the richer [AppointmentWithServices] which includes the [customer] object.
     */
    fun getAppointmentWithServicesById(appointmentId: Int): AppointmentWithServices? {
        connection.prepareStatement("SELECT * FROM appointments WHERE id = ?").use { stmt ->
            stmt.setInt(1, appointmentId)
            val rs = stmt.executeQuery()
            if (!rs.next()) return null
            val services = getServicesForAppointment(appointmentId)
            return AppointmentWithServices(
                id = appointmentId,
                employeeId = rs.getInt("employee_id"),
                shopId = rs.getInt("shop_id"),
                dateTime = rs.getLong("date_time"),
                duration = rs.getInt("duration"),
                price = rs.getDouble("price"),
                services = services,
                customer = getCustomerById(rs.getInt("customer_id")),
                employee = getEmployeeById(rs.getInt("employee_id")),
                status = try { rs.getString("status") ?: "Waiting" } catch (_: Exception) { "Waiting" },
                ongoingStartedAt = try { rs.getLong("ongoing_started_at").takeIf { !rs.wasNull() } } catch (_: Exception) { null },
                completedAt = try { rs.getLong("completed_at").takeIf { !rs.wasNull() } } catch (_: Exception) { null },
                actualDurationMinutes = try { rs.getInt("actual_duration_minutes").takeIf { !rs.wasNull() } } catch (_: Exception) { null },
            )
        }
    }

    fun getAppointmentsForShop(shopId: Int): List<AppointmentWithServices> {
        connection.prepareStatement("SELECT * FROM appointments WHERE shop_id = ? ORDER BY date_time ASC").use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            val appointments = mutableListOf<AppointmentWithServices>()
            while (rs.next()) {
                val appointmentId = rs.getInt("id")
                val services = getServicesForAppointment(appointmentId)
                appointments.add(
                    AppointmentWithServices(
                        id = appointmentId,
                        employeeId = rs.getInt("employee_id"),
                        shopId = rs.getInt("shop_id"),
                        dateTime = rs.getLong("date_time"),
                        duration = rs.getInt("duration"),
                        price = rs.getDouble("price"),
                        services = services,
                        customer = getCustomerById(rs.getInt("customer_id")),
                        employee = getEmployeeById(rs.getInt("employee_id")),
                        status = try { rs.getString("status") ?: "Waiting" } catch (_: Exception) { "Waiting" },
                        ongoingStartedAt = try { rs.getLong("ongoing_started_at").takeIf { !rs.wasNull() } } catch (_: Exception) { null },
                        completedAt = try { rs.getLong("completed_at").takeIf { !rs.wasNull() } } catch (_: Exception) { null },
                        actualDurationMinutes = try { rs.getInt("actual_duration_minutes").takeIf { !rs.wasNull() } } catch (_: Exception) { null },
                    )
                )
            }
            return appointments
        }
    }

    /**
     * Update workflow status of an appointment.
     * - Waiting → Ongoing: records ongoing_started_at = now, clears completed fields.
     * - Ongoing → Done:    records completed_at = now, computes actualDurationMinutes from ongoingStartedAt.
     * - Any   → Waiting:   clears all timing fields (reset / undo).
     */
    fun updateAppointmentStatus(appointmentId: Int, newStatus: String) {
        val now = System.currentTimeMillis()
        // Read current state for duration computation
        val current = getAppointmentWithServicesById(appointmentId)
        when (newStatus) {
            "Ongoing" -> connection.prepareStatement(
                "UPDATE appointments SET status=?, ongoing_started_at=?, completed_at=NULL, actual_duration_minutes=NULL WHERE id=?"
            ).use { stmt -> stmt.setString(1, "Ongoing"); stmt.setLong(2, now); stmt.setInt(3, appointmentId); stmt.executeUpdate() }
            "Done" -> {
                val startMs = current?.ongoingStartedAt
                val actualMin = if (startMs != null) ((now - startMs) / 60_000L).toInt().coerceAtLeast(0) else null
                connection.prepareStatement(
                    "UPDATE appointments SET status=?, completed_at=?, actual_duration_minutes=? WHERE id=?"
                ).use { stmt ->
                    stmt.setString(1, "Done")
                    stmt.setLong(2, now)
                    if (actualMin != null) stmt.setInt(3, actualMin) else stmt.setNull(3, java.sql.Types.INTEGER)
                    stmt.setInt(4, appointmentId)
                    stmt.executeUpdate()
                }
            }
            else -> connection.prepareStatement(
                "UPDATE appointments SET status='Waiting', ongoing_started_at=NULL, completed_at=NULL, actual_duration_minutes=NULL WHERE id=?"
            ).use { stmt -> stmt.setInt(1, appointmentId); stmt.executeUpdate() }
        }
    }

    /**
     * Automatically completes any appointments that are still "Ongoing"
     * but whose start time was more than [stallMinutes] minutes ago
     * (default 120 min = 2 hours, matching the app UI lock-out rule).
     *
     * Called before appointment list reads so the app always sees the latest state.
     * Returns the number of rows updated.
     */
    fun autoCompleteStaleOngoingAppointments(stallMinutes: Long = 120L): Int {
        val now = System.currentTimeMillis()
        val stallMs = stallMinutes * 60_000L
        val cutoff = now - stallMs

        // Collect all stale Ongoing rows
        val rows = mutableListOf<Triple<Int, Long, Long?>>() // id, dateTime, ongoingStartedAt
        connection.prepareStatement(
            "SELECT id, date_time, ongoing_started_at FROM appointments WHERE status = 'Ongoing' AND date_time <= ?"
        ).use { stmt ->
            stmt.setLong(1, cutoff)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                val osaRaw = rs.getLong("ongoing_started_at")
                val osa = if (rs.wasNull()) null else osaRaw
                rows += Triple(rs.getInt("id"), rs.getLong("date_time"), osa)
            }
        }

        if (rows.isEmpty()) return 0

        var updated = 0
        for ((id, dateTime, ongoingStartedAt) in rows) {
            val startMs = ongoingStartedAt ?: dateTime
            val actualMin = ((now - startMs) / 60_000L).toInt().coerceAtLeast(0)
            connection.prepareStatement(
                "UPDATE appointments SET status='Done', completed_at=?, actual_duration_minutes=? WHERE id=?"
            ).use { stmt ->
                stmt.setLong(1, now)
                stmt.setInt(2, actualMin)
                stmt.setInt(3, id)
                updated += stmt.executeUpdate()
            }
        }

        if (updated > 0) {
        }
        return updated
    }

    /**
     * Manual correction edit for an appointment (excluding services).
     * Used when manager long-presses the card headline and edits details.
     */
    fun updateAppointmentFull(
        appointmentId: Int,
        dateTime: Long,
        duration: Int,
        price: Double,
        status: String,
        actualDurationMinutes: Int?,
    ) {
        connection.prepareStatement(
            "UPDATE appointments SET date_time=?, duration=?, price=?, status=?, actual_duration_minutes=? WHERE id=?"
        ).use { stmt ->
            stmt.setLong(1, dateTime)
            stmt.setInt(2, duration)
            stmt.setDouble(3, price)
            stmt.setString(4, status)
            if (actualDurationMinutes != null) stmt.setInt(5, actualDurationMinutes) else stmt.setNull(5, java.sql.Types.INTEGER)
            stmt.setInt(6, appointmentId)
            stmt.executeUpdate()
        }
    }


    // Fetch services linked to an appointment
    fun getServicesForAppointment(appointmentId: Int): List<Service> {
        val services = mutableListOf<Service>()
        connection.prepareStatement(
            """
        SELECT s.id, s.name, s.price, s.duration
        FROM appointment_services aps
        JOIN services s ON aps.service_id = s.id
        WHERE aps.appointment_id = ?
        """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, appointmentId)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                services.add(Service(rs.getInt("id"), rs.getString("name"), rs.getDouble("price"), rs.getInt("duration")))
            }
        }
        return services
    }


    fun getAllServices(): List<Service> {
        val services = mutableListOf<Service>()
        connection.prepareStatement("SELECT id, name, price, duration FROM services").use { stmt ->
            val rs = stmt.executeQuery()
            while (rs.next()) {
                services.add(
                    Service(
                        rs.getInt("id"),
                        rs.getString("name"),
                        rs.getDouble("price"),
                        rs.getInt("duration")
                    )
                )
            }
        }
        return services
    }

    fun addService(name: String, price: Double, duration: Int) {
        connection.prepareStatement("INSERT INTO services (name, price, duration) VALUES (?, ?, ?)").use { stmt ->
            stmt.setString(1, name)
            stmt.setDouble(2, price)
            stmt.setInt(3, duration)
            stmt.executeUpdate()
        }
    }

    fun deleteService(id: Int) {
        connection.prepareStatement("DELETE FROM services WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            stmt.executeUpdate()
        }
    }

    fun getServiceById(id: Int): Service? {
        connection.prepareStatement("SELECT id, name, price, duration FROM services WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            val rs = stmt.executeQuery()
            return if (rs.next()) {
                Service(rs.getInt("id"), rs.getString("name"), rs.getDouble("price"), rs.getInt("duration"))
            } else null
        }
    }

    fun getServicesForEmployee(employeeId: Int): List<Service> {
        val services = mutableListOf<Service>()
        connection.prepareStatement(
            """
        SELECT s.id, s.name, s.price, s.duration
        FROM services s
        JOIN employee_services es ON s.id = es.service_id
        WHERE es.employee_id = ?
        """
        ).use { stmt ->
            stmt.setInt(1, employeeId)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                services.add(
                    Service(
                        id = rs.getInt("id"),
                        name = rs.getString("name"),
                        price = rs.getDouble("price"),
                        duration = rs.getInt("duration")
                    )
                )
            }
        }
        return services
    }

    fun updateService(id: Int, name: String, price: Double, duration: Int) {
        connection.prepareStatement("UPDATE services SET name = ?, price = ?, duration = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, name)
            stmt.setDouble(2, price)
            stmt.setInt(3, duration)
            stmt.setInt(4, id)
            stmt.executeUpdate()
        }
    }

    fun getAllEmployees(): List<Employee> {
        val employees = mutableListOf<Employee>()
        connection.prepareStatement("SELECT id, name, phone FROM employees").use { stmt ->
            val rs = stmt.executeQuery()
            while (rs.next()) {
                employees.add(
                    Employee(
                        rs.getInt("id"),
                        rs.getString("name"),
                        rs.getString("phone")
                    )
                )
            }
        }
        return employees
    }

    fun addEmployee(name: String, phone: String?) {
        connection.prepareStatement("INSERT INTO employees (name, phone) VALUES (?, ?)").use { stmt ->
            stmt.setString(1, name)
            stmt.setString(2, phone)
            stmt.executeUpdate()
        }
    }

    fun deleteEmployee(id: Int) {
        connection.prepareStatement("DELETE FROM employees WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            stmt.executeUpdate()
        }
    }

    fun getEmployeeById(id: Int): Employee? {
        connection.prepareStatement("SELECT id, name, phone FROM employees WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            val rs = stmt.executeQuery()
            return if (rs.next()) {
                Employee(rs.getInt("id"), rs.getString("name"), rs.getString("phone"))
            } else null
        }
    }

    /** Ids of the employees assigned to any of [shopIds]. */
    fun getEmployeeIdsForShops(shopIds: Collection<Int>): Set<Int> {
        if (shopIds.isEmpty()) return emptySet()
        val marks = shopIds.joinToString(",") { "?" }
        connection.prepareStatement("SELECT DISTINCT employee_id FROM employee_shop WHERE shop_id IN ($marks)").use { stmt ->
            shopIds.forEachIndexed { i, id -> stmt.setInt(i + 1, id) }
            val rs = stmt.executeQuery()
            val out = HashSet<Int>()
            while (rs.next()) out.add(rs.getInt(1))
            return out
        }
    }

    fun getEmployeesForShop(shopId: Int): List<Employee> {
        val employees = mutableListOf<Employee>()
        connection.prepareStatement(
            """
        SELECT e.id, e.name, e.phone
        FROM employees e
        JOIN employee_shop es ON e.id = es.employee_id
        WHERE es.shop_id = ?
        """
        ).use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                employees.add(
                    Employee(
                        id = rs.getInt("id"),
                        name = rs.getString("name"),
                        phone = rs.getString("phone")
                    )
                )
            }
        }
        return employees
    }

    /**
     * Returns only employees that are assigned to the shop AND currently marked available.
     *
     * Used for booking UIs so managers/customers don't see therapists that are off.
     */
    fun getAvailableEmployeesForShop(shopId: Int): List<Employee> {
        return try {
            val employees = mutableListOf<Employee>()
            connection.prepareStatement(
                """
                SELECT e.id, e.name, e.phone
                FROM employees e
                JOIN employee_shop es ON e.id = es.employee_id
                WHERE es.shop_id = ? AND es.available = 1
                ORDER BY e.id
                """.trimIndent()
            ).use { stmt ->
                stmt.setInt(1, shopId)
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    employees.add(
                        Employee(
                            id = rs.getInt("id"),
                            name = rs.getString("name"),
                            phone = rs.getString("phone"),
                        )
                    )
                }
            }
            employees
        } catch (_: Exception) {
            // Older DB without column => treat all assigned employees as available
            getEmployeesForShop(shopId)
        }
    }

    // =========================================================================
    // Employee availability per shop (manager controlled)
    // =========================================================================

    /** Returns true if employee is available for the shop. Default = true if row/column missing. */
    fun isEmployeeAvailable(shopId: Int, employeeId: Int): Boolean {
        val sql = "SELECT available FROM employee_shop WHERE shop_id = ? AND employee_id = ? LIMIT 1"
        return try {
            connection.prepareStatement(sql).use { stmt ->
                stmt.setInt(1, shopId)
                stmt.setInt(2, employeeId)
                val rs = stmt.executeQuery()
                if (rs.next()) {
                    rs.getInt("available") != 0
                } else {
                    // Not assigned => treat as unavailable
                    false
                }
            }
        } catch (e: Exception) {
            // If column doesn't exist in older DBs, default to available to avoid breaking.
            true
        }
    }

    /** Sets availability for an employee in a shop. Returns false if no employee_shop row exists. */
    fun setEmployeeAvailable(shopId: Int, employeeId: Int, available: Boolean): Boolean {
        val sql = "UPDATE employee_shop SET available = ? WHERE shop_id = ? AND employee_id = ?"
        return connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, if (available) 1 else 0)
            stmt.setInt(2, shopId)
            stmt.setInt(3, employeeId)
            stmt.executeUpdate() > 0
        }
    }

    fun listEmployeeAvailabilityForShop(shopId: Int): List<EmployeeAvailability> {
        val sql = "SELECT employee_id, shop_id, available FROM employee_shop WHERE shop_id = ? ORDER BY employee_id"
        return try {
            connection.prepareStatement(sql).use { stmt ->
                stmt.setInt(1, shopId)
                val rs = stmt.executeQuery()
                buildList {
                    while (rs.next()) {
                        add(
                            EmployeeAvailability(
                                employeeId = rs.getInt("employee_id"),
                                shopId = rs.getInt("shop_id"),
                                available = rs.getInt("available") != 0,
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            // Column missing, return all assigned employees as available
            getEmployeesForShop(shopId).map { emp ->
                EmployeeAvailability(employeeId = emp.id, shopId = shopId, available = true)
            }
        }
    }


    fun updateEmployee(id: Int, name: String, phone: String?) {
        connection.prepareStatement("UPDATE employees SET name = ?, phone = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, name)
            stmt.setString(2, phone)
            stmt.setInt(3, id)
            stmt.executeUpdate()
        }
    }

    /**
     * SQL for the name shown on calls and messages: the therapist's name when the shop has
     * exactly one therapist, otherwise the shop name. [alias] is the alias of the shops table.
     */
    private fun shopDisplayNameSql(alias: String): String = """
        COALESCE(
            CASE WHEN (SELECT COUNT(*) FROM employee_shop dn WHERE dn.shop_id = $alias.id) = 1
                 THEN (SELECT NULLIF(trim(de.name), '') FROM employee_shop dn JOIN employees de ON de.id = dn.employee_id
                       WHERE dn.shop_id = $alias.id)
            END,
            $alias.name)
    """.trimIndent()

    /**
     * True if [managerId] covers [shopId] — either as the shop's PRIMARY manager
     * (shops.manager_id) or as a member of the shop's call pool (shop_manager).
     */
    fun isManagerOfShop(managerId: Int, shopId: Int): Boolean {
        val sql = """
            SELECT 1 FROM shops WHERE id = ? AND manager_id = ?
            UNION ALL
            SELECT 1 FROM shop_manager WHERE shop_id = ? AND manager_id = ?
            LIMIT 1
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setInt(2, managerId)
            stmt.setInt(3, shopId)
            stmt.setInt(4, managerId)
            val rs = stmt.executeQuery()
            val isAuthorized = rs.next()
            rs.close()
            return isAuthorized
        }
    }


    fun getAllManagers(): List<Manager> {
        val result = mutableListOf<Manager>()
        connection.prepareStatement("SELECT * FROM managers").use { stmt ->
            val rs = stmt.executeQuery()
            while (rs.next()) {
                result.add(
                    Manager(
                        rs.getInt("id"),
                        rs.getString("name"),
                        rs.getString("username"),
                        rs.getString("password_hash"),
                        rs.getString("phone")
                    )
                )
            }
        }
        return result
    }

    fun getManagerById(id: Int): Manager? {
        connection.prepareStatement("SELECT id, name, phone, username FROM managers WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            val rs = stmt.executeQuery()
            return if (rs.next()) {
                Manager(
                    id = rs.getInt("id"),
                    name = rs.getString("name"),
                    phone = rs.getString("phone"),
                    passwordHash = "",
                    username = rs.getString("username")
                )
            } else {
                null
            }
        }
    }

    fun updateManager(id: Int, name: String, phone: String, username: String) {
        connection.prepareStatement("UPDATE managers SET name = ?, phone = ?, username = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, name)
            stmt.setString(2, phone)
            stmt.setString(3, username)
            stmt.setInt(4, id)
            stmt.executeUpdate()
        }
    }

    /** Sets a new BCrypt-hashed password for a manager. Used from the owner portal. */
    fun updateManagerPassword(id: Int, newPassword: String) {
        val hash = BCrypt.hashpw(newPassword, BCrypt.gensalt())
        connection.prepareStatement("UPDATE managers SET password_hash = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, hash)
            stmt.setInt(2, id)
            stmt.executeUpdate()
        }
    }

    fun deleteManager(id: Int) {
        // Cascade the manager's call-pool memberships and duty state too. Otherwise a
        // deleted manager lingers in shops' covering sets (getManagerIdsForShop), which
        // drives the dialplan's dialable mgr{id} targets, and in duty-aware routing.
        connection.prepareStatement("DELETE FROM shop_manager WHERE manager_id = ?").use {
            it.setInt(1, id); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM manager_duty WHERE manager_id = ?").use {
            it.setInt(1, id); it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM managers WHERE id = ?").use {
            it.setInt(1, id); it.executeUpdate()
        }
    }

    /** Whether this manager may open the web backend (admin UI) inside the app. Default off. */
    fun getManagerWebAdminAccess(id: Int): Boolean {
        connection.prepareStatement("SELECT web_admin_access FROM managers WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            val rs = stmt.executeQuery()
            return rs.next() && rs.getInt(1) != 0
        }
    }

    fun setManagerWebAdminAccess(id: Int, allowed: Boolean) {
        connection.prepareStatement("UPDATE managers SET web_admin_access = ? WHERE id = ?").use { stmt ->
            stmt.setInt(1, if (allowed) 1 else 0)
            stmt.setInt(2, id)
            stmt.executeUpdate()
        }
    }

    /** Whether this manager may edit duty and call pools from the app. Default off. */
    fun getManagerCanManagePools(id: Int): Boolean {
        connection.prepareStatement("SELECT can_manage_pools FROM managers WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            val rs = stmt.executeQuery()
            return rs.next() && rs.getInt(1) != 0
        }
    }

    fun setManagerCanManagePools(id: Int, allowed: Boolean) {
        connection.prepareStatement("UPDATE managers SET can_manage_pools = ? WHERE id = ?").use { stmt ->
            stmt.setInt(1, if (allowed) 1 else 0)
            stmt.setInt(2, id)
            stmt.executeUpdate()
        }
    }

    /** Whether this manager is an owner manager: sees and configures every shop of the owner. Default off. */
    fun getManagerIsOwnerManager(id: Int): Boolean {
        connection.prepareStatement("SELECT owner_manager FROM managers WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            val rs = stmt.executeQuery()
            return rs.next() && rs.getInt(1) != 0
        }
    }

    fun setManagerIsOwnerManager(id: Int, ownerManager: Boolean) {
        connection.prepareStatement("UPDATE managers SET owner_manager = ? WHERE id = ?").use { stmt ->
            stmt.setInt(1, if (ownerManager) 1 else 0)
            stmt.setInt(2, id)
            stmt.executeUpdate()
        }
    }

    /** The shops a manager sees in the app: those where the manager is primary manager or in the call pool. */
    fun getVisibleShopsForManager(managerId: Int): List<Shop> = getShopsForManager(managerId)

    fun getVisibleShopIdsForManager(managerId: Int): Set<Int> =
        getVisibleShopsForManager(managerId).map { it.id }.toSet()

    /** True when the shop is one of the manager's visible shops (see [getVisibleShopsForManager]). */
    fun canManagerSeeShop(managerId: Int, shopId: Int): Boolean = isManagerOfShop(managerId, shopId)

    /**
     * True when one of [shopIds] has had contact with the customer: an SMS, a call or a booking
     * by customer id or by the customer's phone number.
     */
    fun customerHasContactWithShops(customerId: Int, shopIds: Collection<Int>): Boolean {
        if (shopIds.isEmpty()) return false
        val phone = getCustomerById(customerId)?.phone ?: ""
        val marks = shopIds.joinToString(",") { "?" }
        val sql = """
            SELECT 1 FROM sms_message WHERE shop_id IN ($marks) AND (customer_id = ? OR counterparty_phone = ?)
            UNION ALL
            SELECT 1 FROM voice_call WHERE shop_id IN ($marks) AND (customer_id = ? OR from_phone = ? OR to_phone = ?)
            UNION ALL
            SELECT 1 FROM appointments WHERE shop_id IN ($marks) AND customer_id = ?
            LIMIT 1
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            var i = 1
            shopIds.forEach { stmt.setInt(i++, it) }
            stmt.setInt(i++, customerId); stmt.setString(i++, phone)
            shopIds.forEach { stmt.setInt(i++, it) }
            stmt.setInt(i++, customerId); stmt.setString(i++, phone); stmt.setString(i++, phone)
            shopIds.forEach { stmt.setInt(i++, it) }
            stmt.setInt(i, customerId)
            return stmt.executeQuery().next()
        }
    }

    private fun hash(input: String): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    fun getManagers(): List<Manager> {
        val sql = "SELECT * FROM managers"
        connection.createStatement().use { stmt ->
            val rs = stmt.executeQuery(sql)
            return buildList {
                while (rs.next()) {
                    add(
                        Manager(
                            id = rs.getInt("id"),
                            name = rs.getString("name"),
                            username = rs.getString("username"),
                            passwordHash = rs.getString("password_hash"),
                            phone = rs.getString("phone")
                        )
                    )
                }
            }
        }
    }

    fun getManagerByUsername(username: String): Manager? {
        connection.prepareStatement("SELECT * FROM managers WHERE username = ?").use { stmt ->
            stmt.setString(1, username)
            val rs = stmt.executeQuery()
            return if (rs.next()) {
                Manager(
                    id = rs.getInt("id"),
                    name = rs.getString("name"),
                    username = rs.getString("username"),
                    passwordHash = rs.getString("password_hash"),
                    phone = rs.getString("phone")
                )
            } else null
        }
    }

    fun addEmployee(employee: Employee): Int {
        val sql = "INSERT INTO employees (name, phone) VALUES (?, ?)"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, employee.name)
            stmt.setString(2, employee.phone)
            stmt.executeUpdate()
            return stmt.generatedKeys?.let { if (it.next()) it.getInt(1) else -1 } ?: -1
        }
    }

    fun getEmployees(): List<Employee> {
        val sql = "SELECT * FROM employees"
        connection.createStatement().use { stmt ->
            val rs = stmt.executeQuery(sql)
            return buildList {
                while (rs.next()) {
                    add(
                        Employee(
                            id = rs.getInt("id"),
                            name = rs.getString("name"),
                            phone = rs.getString("phone")
                        )
                    )
                }
            }
        }
    }

    fun removeEmployeeFromAllShops(employeeId: Int) {
        connection.prepareStatement("DELETE FROM employee_shop WHERE employee_id = ?").use {
            it.setInt(1, employeeId)
            it.executeUpdate()
        }
    }

    fun getShopIdForEmployee(employeeId: Int): Int? {
        connection.prepareStatement("SELECT shop_id FROM employee_shop WHERE employee_id = ?").use {
            it.setInt(1, employeeId)
            val rs = it.executeQuery()
            return if (rs.next()) rs.getInt("shop_id") else null
        }
    }

    /**
     * All shops a manager covers: the shops they PRIMARY-manage (shops.manager_id)
     * plus any shop whose call pool (shop_manager) includes them. Deduplicated.
     */
    fun getShopsForManager(managerId: Int): List<Shop> {
        val shops = mutableListOf<Shop>()
        connection.prepareStatement(
            """
            SELECT DISTINCT s.id, s.name, s.address, s.directions, s.manager_id
            FROM shops s
            LEFT JOIN shop_manager sm ON sm.shop_id = s.id
            WHERE s.manager_id = ? OR sm.manager_id = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, managerId)
            stmt.setInt(2, managerId)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                val shop = Shop(
                    id = rs.getInt("id"),
                    name = rs.getString("name"),
                    address = rs.getString("address"),
                    directions = rs.getString("directions"),
                    managerId = rs.getInt("manager_id")
                )
                shops.add(shop)
            }
        }
        return shops
    }

    // =========================================================================
    // Manager pool + duty  (see docs/manager-pool-plan.md)
    // =========================================================================

    /**
     * All manager ids that cover [shopId]: the shop's primary manager (shops.manager_id)
     * ∪ its call pool (shop_manager). Deduplicated; order not guaranteed.
     */
    fun getManagerIdsForShop(shopId: Int): List<Int> {
        val sql = """
            SELECT manager_id FROM shops        WHERE id = ?      AND manager_id IS NOT NULL
            UNION
            SELECT manager_id FROM shop_manager WHERE shop_id = ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setInt(2, shopId)
            val rs = stmt.executeQuery()
            val ids = mutableListOf<Int>()
            while (rs.next()) rs.getInt(1).takeIf { !rs.wasNull() && it > 0 }?.let { ids.add(it) }
            return ids
        }
    }

    /** The additional call-pool members for a shop (shop_manager rows only, excludes primary). */
    fun getShopPoolManagerIds(shopId: Int): List<Int> {
        connection.prepareStatement("SELECT manager_id FROM shop_manager WHERE shop_id = ?").use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            val ids = mutableListOf<Int>()
            while (rs.next()) ids.add(rs.getInt(1))
            return ids
        }
    }

    /**
     * Replaces a shop's call pool with exactly [managerIds]. Rows carry the shop's
     * owner_id for tenant scoping. The primary manager (shops.manager_id) is managed
     * separately via [updateShop]; passing it here too is harmless (union deduplicates).
     */
    fun setShopPool(shopId: Int, managerIds: List<Int>) {
        val ownerId = getOwnerIdForShop(shopId)
        val now = System.currentTimeMillis()
        val wanted = managerIds.filter { it > 0 }.toSet()
        connection.prepareStatement("DELETE FROM shop_manager WHERE shop_id = ?").use { stmt ->
            stmt.setInt(1, shopId)
            stmt.executeUpdate()
        }
        if (wanted.isEmpty()) return
        connection.prepareStatement(
            "INSERT OR IGNORE INTO shop_manager (shop_id, manager_id, owner_id, created_at) VALUES (?, ?, ?, ?)"
        ).use { stmt ->
            for (mid in wanted) {
                stmt.setInt(1, shopId)
                stmt.setInt(2, mid)
                if (ownerId != null) stmt.setInt(3, ownerId) else stmt.setNull(3, java.sql.Types.INTEGER)
                stmt.setLong(4, now)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }

    /**
     * Adds one manager to a shop's call pool. The row carries the shop's owner_id for tenant
     * scoping. Adding a manager who is already in the pool changes nothing.
     *
     * This is the additive counterpart to [setShopPool], which replaces the whole pool: a caller
     * that knows only the one manager it wants to add uses this and leaves the rest of the pool
     * untouched.
     */
    fun addManagerToShopPool(shopId: Int, managerId: Int) {
        val ownerId = getOwnerIdForShop(shopId)
        connection.prepareStatement(
            "INSERT OR IGNORE INTO shop_manager (shop_id, manager_id, owner_id, created_at) VALUES (?, ?, ?, ?)"
        ).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setInt(2, managerId)
            if (ownerId != null) stmt.setInt(3, ownerId) else stmt.setNull(3, java.sql.Types.INTEGER)
            stmt.setLong(4, System.currentTimeMillis())
            stmt.executeUpdate()
        }
    }

    /**
     * Removes one manager from a shop's call pool. Removing a manager who is not in the pool
     * changes nothing. The shop's primary manager (shops.manager_id) is a separate field and is
     * not affected.
     */
    fun removeManagerFromShopPool(shopId: Int, managerId: Int) {
        connection.prepareStatement(
            "DELETE FROM shop_manager WHERE shop_id = ? AND manager_id = ?"
        ).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setInt(2, managerId)
            stmt.executeUpdate()
        }
    }

    /**
     * Applies duty and pool changes in one transaction: either all are written or none.
     * The caller validates ownership and primary-manager cells first (see [CallPoolMatrix]).
     */
    fun applyCallPoolChanges(changes: List<CallPoolChange>) {
        if (changes.isEmpty()) return
        inTransaction {
            for (c in changes) {
                when {
                    c.shopId == null -> setManagerDuty(c.managerId, c.value)
                    c.value -> addManagerToShopPool(c.shopId, c.managerId)
                    else -> removeManagerFromShopPool(c.shopId, c.managerId)
                }
            }
        }
    }

    /** Sets a manager's owner. Repairs rows written before owner scoping was enforced. */
    fun setManagerOwner(managerId: Int, ownerId: Int) {
        connection.prepareStatement("UPDATE managers SET owner_id = ? WHERE id = ?").use { stmt ->
            stmt.setInt(1, ownerId)
            stmt.setInt(2, managerId)
            stmt.executeUpdate()
        }
    }

    /**
     * Tenant-wide on/off-duty state for a manager. Absent row = ON duty (opt-out model):
     * a manager rings by default and must explicitly go off duty. This also preserves the
     * pre-feature "always rings" behaviour for managers who never touch the toggle.
     */
    fun isManagerOnDuty(managerId: Int): Boolean {
        connection.prepareStatement("SELECT on_duty FROM manager_duty WHERE manager_id = ?").use { stmt ->
            stmt.setInt(1, managerId)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt("on_duty") != 0 else true
        }
    }

    /** Sets a manager's tenant-wide duty flag (upsert). */
    fun setManagerDuty(managerId: Int, onDuty: Boolean) {
        val ownerId = getOwnerIdForManager(managerId)
        val now = System.currentTimeMillis()
        connection.prepareStatement("""
            INSERT INTO manager_duty (manager_id, owner_id, on_duty, updated_at)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(manager_id) DO UPDATE SET
                on_duty = excluded.on_duty,
                owner_id = excluded.owner_id,
                updated_at = excluded.updated_at
        """.trimIndent()).use { stmt ->
            stmt.setInt(1, managerId)
            if (ownerId != null) stmt.setInt(2, ownerId) else stmt.setNull(2, java.sql.Types.INTEGER)
            stmt.setInt(3, if (onDuty) 1 else 0)
            stmt.setLong(4, now)
            stmt.executeUpdate()
        }
    }

    /**
     * The manager ids that should ring for an inbound call to [shopId]: covering
     * managers (primary ∪ pool) who are currently on duty. Used by Phase-3 routing.
     */
    fun getOnDutyManagerIdsForShop(shopId: Int): List<Int> =
        getManagerIdsForShop(shopId).filter { isManagerOnDuty(it) }

    // ── Generic app settings (small global config, editable from the web admin) ──────
    fun getSetting(key: String): String? {
        connection.prepareStatement("SELECT value FROM app_setting WHERE key = ?").use { st ->
            st.setString(1, key)
            val rs = st.executeQuery()
            return if (rs.next()) rs.getString("value") else null
        }
    }

    fun setSetting(key: String, value: String?) {
        if (value == null) {
            connection.prepareStatement("DELETE FROM app_setting WHERE key = ?").use { st ->
                st.setString(1, key); st.executeUpdate()
            }
            return
        }
        connection.prepareStatement("INSERT OR REPLACE INTO app_setting(key, value) VALUES(?, ?)").use { st ->
            st.setString(1, key); st.setString(2, value); st.executeUpdate()
        }
    }

    // =========================================================================
    // Call recording (admin-only)
    // =========================================================================

    /**
     * Whether calls with [phone] are currently recorded, and the reason if so.
     *
     * Requires an **active, unexpired** rule. Rules expire by default (see
     * [addCallRecordingRule]) because recording is a response to a specific situation, not a
     * permanent change in how the shop treats someone — an expiry that has to be renewed is
     * what stops this quietly becoming forever.
     *
     * Returns null when not recording, including on any error: a failure to read the rule must
     * never cause recording, which is the fail-safe direction for a covert capability.
     */
    fun getActiveCallRecordingRule(phone: String, now: Long = System.currentTimeMillis()): CallRecordingRule? {
        val p = phone.trim()
        if (p.isBlank()) return null
        val sql = """
            SELECT id, phone_e164, active, reason, created_at, created_by, expires_at
              FROM call_recording_rule
             WHERE phone_e164 = ? AND active = 1
               AND (expires_at IS NULL OR expires_at > ?)
             ORDER BY id DESC LIMIT 1
        """.trimIndent()
        return runCatching {
            connection.prepareStatement(sql).use { stmt ->
                stmt.setString(1, p)
                stmt.setLong(2, now)
                val rs = stmt.executeQuery()
                if (!rs.next()) null else CallRecordingRule(
                    id = rs.getInt("id"),
                    phone = rs.getString("phone_e164") ?: "",
                    active = rs.getInt("active") != 0,
                    reason = rs.getString("reason") ?: "",
                    createdAt = rs.getLong("created_at"),
                    createdBy = rs.getString("created_by") ?: "",
                    expiresAt = rs.getLong("expires_at").takeIf { !rs.wasNull() },
                )
            }
        }.getOrNull()
    }

    /** Adds a recording rule. [expiresAt] defaults to 90 days out; pass null for no expiry. */
    fun addCallRecordingRule(
        phone: String,
        reason: String,
        createdBy: String,
        expiresAt: Long? = System.currentTimeMillis() + 90L * 24 * 60 * 60 * 1000,
    ): Int {
        val sql = """
            INSERT INTO call_recording_rule (phone_e164, active, reason, created_at, created_by, expires_at)
            VALUES (?, 1, ?, ?, ?, ?)
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, phone.trim())
            stmt.setString(2, reason.trim())
            stmt.setLong(3, System.currentTimeMillis())
            stmt.setString(4, createdBy)
            if (expiresAt != null) stmt.setLong(5, expiresAt) else stmt.setNull(5, java.sql.Types.INTEGER)
            stmt.executeUpdate()
        }
        val id = connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            if (rs.next()) rs.getInt(1) else -1
        }
        logCallRecordingAccess(null, "enable", createdBy, "phone=${maskPhone(phone)} reason=${reason.take(120)}")
        return id
    }

    fun deactivateCallRecordingRule(id: Int, actor: String): Boolean {
        connection.prepareStatement("UPDATE call_recording_rule SET active = 0 WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            val n = stmt.executeUpdate()
            if (n > 0) logCallRecordingAccess(null, "disable", actor, "ruleId=$id")
            return n > 0
        }
    }

    fun listCallRecordingRules(): List<CallRecordingRule> {
        val sql = """
            SELECT id, phone_e164, active, reason, created_at, created_by, expires_at
              FROM call_recording_rule ORDER BY active DESC, id DESC
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            val rs = stmt.executeQuery()
            val out = mutableListOf<CallRecordingRule>()
            while (rs.next()) {
                out += CallRecordingRule(
                    id = rs.getInt("id"),
                    phone = rs.getString("phone_e164") ?: "",
                    active = rs.getInt("active") != 0,
                    reason = rs.getString("reason") ?: "",
                    createdAt = rs.getLong("created_at"),
                    createdBy = rs.getString("created_by") ?: "",
                    expiresAt = rs.getLong("expires_at").takeIf { !rs.wasNull() },
                )
            }
            return out
        }
    }

    /** Registers a recording the dialplan is about to create, returning its row id. */
    fun createCallRecording(
        phone: String,
        shopId: Int,
        direction: String,
        path: String,
        callId: Int? = null,
        startedAt: Long = System.currentTimeMillis(),
    ): Int {
        val sql = """
            INSERT INTO call_recording (call_id, phone_e164, shop_id, direction, path, started_at)
            VALUES (?, ?, ?, ?, ?, ?)
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            if (callId != null) stmt.setInt(1, callId) else stmt.setNull(1, java.sql.Types.INTEGER)
            stmt.setString(2, phone.trim())
            stmt.setInt(3, shopId)
            stmt.setString(4, direction)
            stmt.setString(5, path)
            stmt.setLong(6, startedAt)
            stmt.executeUpdate()
        }
        return connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            if (rs.next()) rs.getInt(1) else -1
        }
    }

    /**
     * The access log, newest first. With [recordingId] null, returns the whole log including the
     * enable/disable events that are not tied to a specific recording.
     *
     * This is the chain of custody: what was handed over, and who had looked at it first.
     */
    fun listCallRecordingAccess(recordingId: Int? = null, limit: Int = 500): List<CallRecordingAccess> {
        val sql = buildString {
            append("SELECT id, recording_id, action, actor, at, note FROM call_recording_access")
            if (recordingId != null) append(" WHERE recording_id = ?")
            append(" ORDER BY at DESC, id DESC LIMIT ?")
        }
        connection.prepareStatement(sql).use { stmt ->
            var i = 1
            if (recordingId != null) stmt.setInt(i++, recordingId)
            stmt.setInt(i, limit)
            val rs = stmt.executeQuery()
            val out = mutableListOf<CallRecordingAccess>()
            while (rs.next()) {
                out += CallRecordingAccess(
                    id = rs.getInt("id"),
                    recordingId = rs.getInt("recording_id").takeIf { !rs.wasNull() },
                    action = rs.getString("action") ?: "",
                    actor = rs.getString("actor") ?: "",
                    at = rs.getLong("at"),
                    note = rs.getString("note"),
                )
            }
            return out
        }
    }

    /**
     * An existing, undeleted recording row for this call, if one was already handed out.
     *
     * The dialplan calls the decision endpoint once per call, but nothing stops it being called
     * again (a retried CURL, a re-entered extension, or anyone holding the shared secret). Each
     * call creating a fresh row would flood `call_recording_access` — which is the chain of
     * custody this feature exists to produce — so the decision is idempotent per call instead.
     */
    fun findCallRecordingByCallId(callId: Int): Pair<Int, String>? {
        val sql = """
            SELECT id, path FROM call_recording
             WHERE call_id = ? AND deleted_at IS NULL
             ORDER BY id DESC LIMIT 1
        """.trimIndent()
        return runCatching {
            connection.prepareStatement(sql).use { stmt ->
                stmt.setInt(1, callId)
                val rs = stmt.executeQuery()
                if (rs.next()) rs.getInt("id") to (rs.getString("path") ?: "") else null
            }
        }.getOrNull()
    }

    /** All recordings, newest first, for the admin list. */
    fun listCallRecordings(limit: Int = 500): List<CallRecording> {
        val sql = """
            SELECT id, call_id, phone_e164, shop_id, direction, path, started_at,
                   duration_ms, size_bytes, sha256, preserved, deleted_at
              FROM call_recording
             WHERE deleted_at IS NULL
             ORDER BY started_at DESC, id DESC LIMIT ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, limit)
            val rs = stmt.executeQuery()
            val out = mutableListOf<CallRecording>()
            while (rs.next()) out += readCallRecording(rs)
            return out
        }
    }

    /** Recordings for one number, newest first — for the customer page. */
    fun listCallRecordingsForPhone(phone: String, limit: Int = 100): List<CallRecording> {
        val p = phone.trim()
        if (p.isBlank()) return emptyList()
        val sql = """
            SELECT id, call_id, phone_e164, shop_id, direction, path, started_at,
                   duration_ms, size_bytes, sha256, preserved, deleted_at
              FROM call_recording
             WHERE phone_e164 = ? AND deleted_at IS NULL
             ORDER BY started_at DESC, id DESC LIMIT ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, p)
            stmt.setInt(2, limit)
            val rs = stmt.executeQuery()
            val out = mutableListOf<CallRecording>()
            while (rs.next()) out += readCallRecording(rs)
            return out
        }
    }

    /** One recording by id, or null. */
    fun getCallRecording(id: Int): CallRecording? {
        val sql = """
            SELECT id, call_id, phone_e164, shop_id, direction, path, started_at,
                   duration_ms, size_bytes, sha256, preserved, deleted_at
              FROM call_recording WHERE id = ? AND deleted_at IS NULL
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, id)
            val rs = stmt.executeQuery()
            return if (rs.next()) readCallRecording(rs) else null
        }
    }

    private fun readCallRecording(rs: java.sql.ResultSet) = CallRecording(
        id = rs.getInt("id"),
        callId = rs.getInt("call_id").takeIf { !rs.wasNull() },
        phone = rs.getString("phone_e164") ?: "",
        shopId = rs.getInt("shop_id"),
        direction = rs.getString("direction") ?: "inbound",
        path = rs.getString("path") ?: "",
        startedAt = rs.getLong("started_at"),
        durationMs = rs.getLong("duration_ms").takeIf { !rs.wasNull() },
        sizeBytes = rs.getLong("size_bytes").takeIf { !rs.wasNull() },
        sha256 = rs.getString("sha256"),
        preserved = rs.getInt("preserved") != 0,
    )

    /** Recordings that have not yet had their size and hash computed. */
    fun listUnfinalisedCallRecordings(limit: Int = 200): List<CallRecording> {
        val sql = """
            SELECT id, call_id, phone_e164, shop_id, direction, path, started_at,
                   duration_ms, size_bytes, sha256, preserved, deleted_at
              FROM call_recording
             WHERE deleted_at IS NULL AND size_bytes IS NULL
             ORDER BY started_at ASC LIMIT ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, limit)
            val rs = stmt.executeQuery()
            val out = mutableListOf<CallRecording>()
            while (rs.next()) out += readCallRecording(rs)
            return out
        }
    }

    /** Recordings older than [cutoff] that are NOT preserved. Preserved rows are never returned. */
    fun listDeletableCallRecordings(cutoff: Long, limit: Int = 500): List<CallRecording> {
        val sql = """
            SELECT id, call_id, phone_e164, shop_id, direction, path, started_at,
                   duration_ms, size_bytes, sha256, preserved, deleted_at
              FROM call_recording
             WHERE deleted_at IS NULL AND preserved = 0 AND started_at < ?
             ORDER BY started_at ASC LIMIT ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, cutoff)
            stmt.setInt(2, limit)
            val rs = stmt.executeQuery()
            val out = mutableListOf<CallRecording>()
            while (rs.next()) out += readCallRecording(rs)
            return out
        }
    }

    /** How many preserved recordings are past [cutoff] and therefore deliberately kept. */
    fun countPreservedPastCutoff(cutoff: Long): Int =
        connection.prepareStatement(
            "SELECT COUNT(*) FROM call_recording WHERE deleted_at IS NULL AND preserved = 1 AND started_at < ?"
        ).use { stmt ->
            stmt.setLong(1, cutoff)
            val rs = stmt.executeQuery()
            if (rs.next()) rs.getInt(1) else 0
        }

    /** Records the finished file's size and hash. `size = 0` means "no audio was ever written". */
    fun finaliseCallRecording(id: Int, sizeBytes: Long, sha256: String?, durationMs: Long?) {
        val sql = """
            UPDATE call_recording SET size_bytes = ?, sha256 = ?, duration_ms = ? WHERE id = ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, sizeBytes)
            stmt.setString(2, sha256)
            if (durationMs != null) stmt.setLong(3, durationMs) else stmt.setNull(3, java.sql.Types.INTEGER)
            stmt.setInt(4, id)
            stmt.executeUpdate()
        }
    }

    /**
     * Marks a recording deleted. The row is KEPT — only `deleted_at` is set — so the record that
     * the recording once existed, and who had accessed it, survives the audio itself.
     */
    fun markCallRecordingDeleted(id: Int, now: Long = System.currentTimeMillis()) {
        connection.prepareStatement("UPDATE call_recording SET deleted_at = ? WHERE id = ?").use { stmt ->
            stmt.setLong(1, now)
            stmt.setInt(2, id)
            stmt.executeUpdate()
        }
    }

    /** Marks a recording as evidence, exempting it from age-based deletion. Audited. */
    fun setCallRecordingPreserved(id: Int, preserved: Boolean, actor: String): Boolean {
        connection.prepareStatement("UPDATE call_recording SET preserved = ? WHERE id = ?").use { stmt ->
            stmt.setInt(1, if (preserved) 1 else 0)
            stmt.setInt(2, id)
            val n = stmt.executeUpdate()
            if (n > 0) logCallRecordingAccess(id, if (preserved) "preserve" else "unpreserve", actor)
            return n > 0
        }
    }

    fun logCallRecordingAccess(recordingId: Int?, action: String, actor: String, note: String? = null) {
        runCatching {
            connection.prepareStatement(
                "INSERT INTO call_recording_access (recording_id, action, actor, at, note) VALUES (?, ?, ?, ?, ?)"
            ).use { stmt ->
                if (recordingId != null) stmt.setInt(1, recordingId) else stmt.setNull(1, java.sql.Types.INTEGER)
                stmt.setString(2, action)
                stmt.setString(3, actor)
                stmt.setLong(4, System.currentTimeMillis())
                stmt.setString(5, note?.take(500))
                stmt.executeUpdate()
            }
        }
    }

    /**
     * The HMAC key used to sign admin/owner session cookies, generated once and persisted.
     *
     * Without a signing key, Ktor's `cookie<T>(name)` serialises a session as plaintext and does
     * not authenticate it — so anyone who can reach the port can hand-write an `ADMIN_SESSION`
     * cookie and be the admin. That is tolerable for a tailnet-only booking admin and not
     * tolerable once the same session gates recordings of a vulnerable person.
     *
     * Kept in `app_setting` rather than an env var so there is nothing to configure and nothing
     * to forget on a redeploy; it is no more exposed than ADMIN_PASSWORD in backend.env, since
     * both are readable by the backend's own user. Rotating it is simply deleting the row, which
     * invalidates every existing session.
     *
     * 32 bytes from [java.security.SecureRandom], hex-encoded.
     */
    fun getOrCreateSessionSigningKey(): String {
        // Must be exactly 64 hex characters (32 bytes). A stored value that is merely "long
        // enough" could be a 16-byte key, and one containing a non-hex character would make
        // Ktor's hex() decoder throw inside install(Sessions) — which would stop the process
        // booting at all. The dialplan CURLs this process on every inbound call, so failing to
        // start is a far worse outcome than a rotated key: on anything unparseable we discard it
        // and generate a fresh one, which only costs everyone a re-login.
        val stored = getSetting("session_signing_key")?.trim()
        if (stored != null && stored.length == 64 && stored.all { it in "0123456789abcdefABCDEF" }) {
            return stored
        }
        if (stored != null) {
            println("[Auth] Stored session signing key is unusable (length=${stored.length}, " +
                    "hex=${stored.all { it in "0123456789abcdefABCDEF" }}) — regenerating rather " +
                    "than failing to start.")
        }
        val bytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        setSetting("session_signing_key", hex)
        println("[Auth] Generated a new session signing key; existing admin/owner sessions are now invalid.")
        return hex
    }

    /** Admin phone that always receives SIP-reachability alerts (set in the web admin; null = none). */
    fun getSipAlertAdminPhone(): String? = getSetting("sip_alert_admin_phone")?.trim()?.takeIf { it.isNotBlank() }
    fun setSipAlertAdminPhone(phone: String?) =
        setSetting("sip_alert_admin_phone", phone?.trim()?.takeIf { it.isNotBlank() })

    // ── Reliability event log (modem restarts, call-blocking detections, …) ──────────
    fun recordReliabilityEvent(severity: String, category: String, shopId: Int?, message: String) {
        connection.prepareStatement(
            "INSERT INTO reliability_event(created_at, severity, category, shop_id, message) VALUES(?,?,?,?,?)"
        ).use { st ->
            st.setLong(1, System.currentTimeMillis())
            st.setString(2, severity)
            st.setString(3, category)
            if (shopId != null) st.setInt(4, shopId) else st.setNull(4, java.sql.Types.INTEGER)
            st.setString(5, message)
            st.executeUpdate()
        }
        // Keep the table small: drop anything beyond the most recent 1000 rows.
        connection.prepareStatement(
            "DELETE FROM reliability_event WHERE id NOT IN (SELECT id FROM reliability_event ORDER BY id DESC LIMIT 1000)"
        ).use { it.executeUpdate() }
    }

    fun getReliabilityEvents(limit: Int = 200): List<ReliabilityEvent> {
        val out = ArrayList<ReliabilityEvent>()
        connection.prepareStatement(
            "SELECT id, created_at, severity, category, shop_id, message FROM reliability_event ORDER BY id DESC LIMIT ?"
        ).use { st ->
            st.setInt(1, limit)
            val rs = st.executeQuery()
            while (rs.next()) {
                val sid = rs.getInt("shop_id").let { if (rs.wasNull()) null else it }
                out.add(ReliabilityEvent(
                    rs.getInt("id"), rs.getLong("created_at"), rs.getString("severity"),
                    rs.getString("category"), sid, rs.getString("message"),
                ))
            }
        }
        return out
    }

    /**
     * The newest failed-SMS event of [shopId] since [sinceMs] whose message names a number that ends in
     * [numberSuffix] (the last digits of the recipient). Null when there is none.
     */
    fun findSmsSendFailure(shopId: Int, sinceMs: Long, numberSuffix: String): ReliabilityEvent? {
        connection.prepareStatement(
            """SELECT id, created_at, severity, category, shop_id, message FROM reliability_event
               WHERE category = 'sms_send_failed' AND shop_id = ? AND created_at >= ? AND message LIKE ?
               ORDER BY id DESC LIMIT 1"""
        ).use { st ->
            st.setInt(1, shopId)
            st.setLong(2, sinceMs)
            st.setString(3, "%$numberSuffix%")
            val rs = st.executeQuery()
            if (!rs.next()) return null
            return ReliabilityEvent(
                rs.getInt("id"), rs.getLong("created_at"), rs.getString("severity"),
                rs.getString("category"), shopId, rs.getString("message"),
            )
        }
    }

    /** Latest reported radio/signal + battery + throttle telemetry for a manager's phone. */
    data class ManagerSignal(
        val managerId: Int,
        val rsrp: Int?, val rsrq: Int?, val level: Int?, val dbm: Int?,
        val transport: String?,
        val batteryPct: Int?, val batteryCharging: Boolean?,
        val dozeWhitelisted: Boolean?, val bgRestricted: Boolean?, val powerSave: Boolean?,
        val dataSaver: String?,
        val appVersion: String?,
        val updatedAt: Long,
    )

    /** Store a manager phone's latest signal + battery + throttle report (one row per manager, overwritten). */
    fun upsertManagerSignal(
        managerId: Int, rsrp: Int?, rsrq: Int?, level: Int?, dbm: Int?, transport: String?,
        batteryPct: Int? = null, batteryCharging: Boolean? = null,
        dozeWhitelisted: Boolean? = null, bgRestricted: Boolean? = null, powerSave: Boolean? = null,
        dataSaver: String? = null, appVersion: String? = null,
    ) {
        fun bit(b: Boolean?) = b?.let { if (it) 1 else 0 }
        connection.prepareStatement("""
            INSERT INTO manager_signal
                (manager_id, rsrp, rsrq, signal_level, signal_dbm, transport, battery_pct, battery_charging,
                 doze_whitelisted, bg_restricted, power_save, data_saver, app_version, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(manager_id) DO UPDATE SET
                rsrp=excluded.rsrp, rsrq=excluded.rsrq, signal_level=excluded.signal_level,
                signal_dbm=excluded.signal_dbm, transport=excluded.transport,
                battery_pct=excluded.battery_pct, battery_charging=excluded.battery_charging,
                doze_whitelisted=excluded.doze_whitelisted, bg_restricted=excluded.bg_restricted,
                power_save=excluded.power_save, data_saver=excluded.data_saver,
                app_version=excluded.app_version, updated_at=excluded.updated_at
        """.trimIndent()).use { stmt ->
            stmt.setInt(1, managerId)
            if (rsrp != null) stmt.setInt(2, rsrp) else stmt.setNull(2, java.sql.Types.INTEGER)
            if (rsrq != null) stmt.setInt(3, rsrq) else stmt.setNull(3, java.sql.Types.INTEGER)
            if (level != null) stmt.setInt(4, level) else stmt.setNull(4, java.sql.Types.INTEGER)
            if (dbm != null) stmt.setInt(5, dbm) else stmt.setNull(5, java.sql.Types.INTEGER)
            if (transport != null) stmt.setString(6, transport) else stmt.setNull(6, java.sql.Types.VARCHAR)
            if (batteryPct != null) stmt.setInt(7, batteryPct) else stmt.setNull(7, java.sql.Types.INTEGER)
            bit(batteryCharging).let { if (it != null) stmt.setInt(8, it) else stmt.setNull(8, java.sql.Types.INTEGER) }
            bit(dozeWhitelisted).let { if (it != null) stmt.setInt(9, it) else stmt.setNull(9, java.sql.Types.INTEGER) }
            bit(bgRestricted).let { if (it != null) stmt.setInt(10, it) else stmt.setNull(10, java.sql.Types.INTEGER) }
            bit(powerSave).let { if (it != null) stmt.setInt(11, it) else stmt.setNull(11, java.sql.Types.INTEGER) }
            if (dataSaver != null) stmt.setString(12, dataSaver) else stmt.setNull(12, java.sql.Types.VARCHAR)
            if (appVersion != null) stmt.setString(13, appVersion) else stmt.setNull(13, java.sql.Types.VARCHAR)
            stmt.setLong(14, System.currentTimeMillis())
            stmt.executeUpdate()
        }
    }

    /** All managers' latest signal reports (for the admin UI / monitoring). */
    fun getAllManagerSignals(): List<ManagerSignal> {
        val out = mutableListOf<ManagerSignal>()
        connection.prepareStatement(
            """SELECT manager_id, rsrp, rsrq, signal_level, signal_dbm, transport, battery_pct, battery_charging,
                      doze_whitelisted, bg_restricted, power_save, data_saver, app_version, updated_at FROM manager_signal"""
        ).use { stmt ->
            val rs = stmt.executeQuery()
            fun ni(col: String): Int? { val v = rs.getInt(col); return if (rs.wasNull()) null else v }
            fun nb(col: String): Boolean? = ni(col)?.let { it != 0 }
            while (rs.next()) {
                out += ManagerSignal(
                    managerId = rs.getInt("manager_id"),
                    rsrp = ni("rsrp"), rsrq = ni("rsrq"), level = ni("signal_level"), dbm = ni("signal_dbm"),
                    transport = rs.getString("transport"),
                    batteryPct = ni("battery_pct"),
                    batteryCharging = nb("battery_charging"),
                    dozeWhitelisted = nb("doze_whitelisted"), bgRestricted = nb("bg_restricted"),
                    powerSave = nb("power_save"), dataSaver = rs.getString("data_saver"),
                    appVersion = rs.getString("app_version"),
                    updatedAt = rs.getLong("updated_at"),
                )
            }
        }
        return out
    }

    /** The per-manager SIP password (mgr{id} endpoint), or null if not provisioned yet. */
    fun getManagerSipPassword(managerId: Int): String? {
        connection.prepareStatement("SELECT sip_password FROM managers WHERE id = ?").use { stmt ->
            stmt.setInt(1, managerId)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getString("sip_password")?.takeIf { it.isNotBlank() } else null
        }
    }

    fun setManagerSipPassword(managerId: Int, password: String) {
        connection.prepareStatement("UPDATE managers SET sip_password = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, password)
            stmt.setInt(2, managerId)
            stmt.executeUpdate()
        }
    }

    // ── Push device tokens (FCM) ─────────────────────────────────────────────

    /** Registers or refreshes a device's push token for a caller (manager/shop). */
    fun upsertDeviceToken(refType: String, refId: Int, token: String, platform: String?, deviceName: String?) {
        val now = System.currentTimeMillis()
        connection.prepareStatement("""
            INSERT INTO device_token (ref_type, ref_id, token, platform, device_name, updated_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(token) DO UPDATE SET
                ref_type = excluded.ref_type,
                ref_id = excluded.ref_id,
                platform = excluded.platform,
                device_name = excluded.device_name,
                updated_at = excluded.updated_at
        """.trimIndent()).use { stmt ->
            stmt.setString(1, refType)
            stmt.setInt(2, refId)
            stmt.setString(3, token)
            stmt.setString(4, platform)
            stmt.setString(5, deviceName)
            stmt.setLong(6, now)
            stmt.executeUpdate()
        }
    }

    fun deleteDeviceToken(token: String) {
        connection.prepareStatement("DELETE FROM device_token WHERE token = ?").use { stmt ->
            stmt.setString(1, token)
            stmt.executeUpdate()
        }
    }

    /** All push tokens registered by the given managers. */
    fun getDeviceTokensForManagers(managerIds: List<Int>): List<String> {
        if (managerIds.isEmpty()) return emptyList()
        val placeholders = managerIds.joinToString(",") { "?" }
        connection.prepareStatement(
            "SELECT token FROM device_token WHERE ref_type = 'manager' AND ref_id IN ($placeholders)"
        ).use { stmt ->
            managerIds.forEachIndexed { i, id -> stmt.setInt(i + 1, id) }
            val rs = stmt.executeQuery()
            val tokens = mutableListOf<String>()
            while (rs.next()) tokens.add(rs.getString("token"))
            return tokens
        }
    }

    fun getAllShops(): List<Shop> {
        val shops = mutableListOf<Shop>()
        connection.prepareStatement("SELECT id, name, address, directions, manager_id FROM shops").use { stmt ->
            val rs = stmt.executeQuery()
            while (rs.next()) {
                shops.add(
                    Shop(
                        rs.getInt("id"),
                        rs.getString("name"),
                        rs.getString("address"),
                        rs.getString("directions"),
                        managerId = rs.getInt("manager_id")
                    )
                )
            }
        }
        return shops
    }

    fun addShop(name: String, address: String?, directions: String?) {
        connection.prepareStatement("INSERT INTO shops (name, address, directions) VALUES (?, ?, ?)").use { stmt ->
            stmt.setString(1, name)
            stmt.setString(2, address)
            stmt.setString(3, directions)
            stmt.executeUpdate()
        }
    }

    /** Deletes the shop and its telephony settings (SIM, modem, SIP passwords). */
    fun deleteShop(id: Int) {
        connection.prepareStatement("DELETE FROM shops WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            stmt.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM shop_telephony_config WHERE shop_id = ?").use { stmt ->
            stmt.setInt(1, id)
            stmt.executeUpdate()
        }
    }

    /** Deletes the telephony settings of shops that no longer exist; returns their shop ids. */
    fun deleteOrphanTelephonyConfigs(): List<Int> {
        val ids = mutableListOf<Int>()
        connection.prepareStatement(
            "SELECT shop_id FROM shop_telephony_config WHERE shop_id NOT IN (SELECT id FROM shops)"
        ).use { stmt ->
            val rs = stmt.executeQuery()
            while (rs.next()) ids += rs.getInt(1)
        }
        connection.prepareStatement(
            "DELETE FROM shop_telephony_config WHERE shop_id NOT IN (SELECT id FROM shops)"
        ).use { it.executeUpdate() }
        return ids
    }

    fun getShopById(id: Int): Shop? {
        connection.prepareStatement("SELECT id, name, address, directions, manager_id FROM shops WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            val rs = stmt.executeQuery()
            return if (rs.next()) {
                Shop(
                    rs.getInt("id"),
                    rs.getString("name"),
                    rs.getString("address"),
                    rs.getString("directions"),
                    managerId = rs.getInt("manager_id")
                )
            } else null
        }
    }

    fun updateShop(id: Int, name: String, address: String?, directions: String?, managerId: Int?) {
        connection.prepareStatement("""
        UPDATE shops SET name = ?, address = ?, directions = ?, manager_id = ?
        WHERE id = ?
    """).use { stmt ->
            stmt.setString(1, name)
            stmt.setString(2, address)
            stmt.setString(3, directions)
            if (managerId != null) stmt.setInt(4, managerId) else stmt.setNull(4, java.sql.Types.INTEGER)
            stmt.setInt(5, id)
            stmt.executeUpdate()
        }
    }


    // Link employee <-> shop
    fun assignEmployeeToShop(employeeId: Int, shopId: Int, exclusive: Boolean = false) {
        if (exclusive) {
            connection.prepareStatement("DELETE FROM employee_shop WHERE employee_id = ?").use { stmt ->
                stmt.setInt(1, employeeId)
                stmt.executeUpdate()
            }
        }

        connection.prepareStatement("""
        INSERT OR IGNORE INTO employee_shop (employee_id, shop_id) VALUES (?, ?)
    """).use { stmt ->
            stmt.setInt(1, employeeId)
            stmt.setInt(2, shopId)
            stmt.executeUpdate()
        }
    }

    fun getEmployeesPerShop(): List<Pair<Shop, Employee>> {
        val result = mutableListOf<Pair<Shop, Employee>>()
        connection.prepareStatement("""
        SELECT s.id, s.name, s.address, s.directions,
               e.id as emp_id, e.name as emp_name, e.phone
        FROM shop_employee se
        JOIN shops s ON se.shop_id = s.id
        JOIN employees e ON se.employee_id = e.id
        ORDER BY s.id, e.id
    """.trimIndent()).use { stmt ->
            val rs = stmt.executeQuery()
            while (rs.next()) {
                val shop = Shop(
                    id = rs.getInt("id"),
                    name = rs.getString("name"),
                    address = rs.getString("address"),
                    directions = rs.getString("directions"),
                    managerId = rs.getInt("manager_id")
                )
                val employee = Employee(
                    id = rs.getInt("emp_id"),
                    name = rs.getString("emp_name"),
                    phone = rs.getString("phone")
                )
                result += shop to employee
            }
        }
        return result
    }


    fun getAllEmployeeServiceRelations(): List<Pair<Employee, Service>> {
        val result = mutableListOf<Pair<Employee, Service>>()
        connection.prepareStatement("""
        SELECT e.id, e.name, e.phone, s.id, s.name, s.price, s.duration
        FROM employee_services es
        JOIN employees e ON e.id = es.employee_id
        JOIN services s ON s.id = es.service_id
        ORDER BY e.id, s.id
    """).use { stmt ->
            val rs = stmt.executeQuery()
            while (rs.next()) {
                val emp = Employee(rs.getInt(1), rs.getString(2), rs.getString(3))
                val svc = Service(rs.getInt(4), rs.getString(5), rs.getDouble(6), rs.getInt(7))
                result.add(emp to svc)
            }
        }
        return result
    }

    fun assignServiceToEmployee(employeeId: Int, serviceId: Int) {
        connection.prepareStatement("INSERT OR IGNORE INTO employee_services (employee_id, service_id) VALUES (?, ?)").use { stmt ->
            stmt.setInt(1, employeeId)
            stmt.setInt(2, serviceId)
            stmt.executeUpdate()
        }
    }

    fun removeServiceFromEmployee(employeeId: Int, serviceId: Int) {
        connection.prepareStatement("DELETE FROM employee_services WHERE employee_id = ? AND service_id = ?").use { stmt ->
            stmt.setInt(1, employeeId)
            stmt.setInt(2, serviceId)
            stmt.executeUpdate()
        }
    }

    fun getEmployeesByShop(shopId: Int): List<Employee> {
        val employees = mutableListOf<Employee>()
        connection.prepareStatement(
            "SELECT e.id, e.name, e.phone FROM employees e JOIN employee_shop es ON e.id = es.employee_id WHERE es.shop_id = ?"
        ).use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                employees.add(Employee(rs.getInt("id"), rs.getString("name"), rs.getString("phone")))
            }
        }
        return employees
    }

    fun getTotalDurationForServices(serviceIds: List<Int>): Int {
        if (serviceIds.isEmpty()) return 0
        val inClause = serviceIds.joinToString(",")
        connection.prepareStatement(
            "SELECT SUM(duration) as total FROM services WHERE id IN ($inClause)"
        ).use { stmt ->
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt("total") else 0
        }
    }

    fun deleteAppointment(id: Int): Boolean {
        connection.prepareStatement("DELETE FROM appointment_services WHERE appointment_id = ?").use { stmt ->
            stmt.setInt(1, id)
            stmt.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM appointments WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            return stmt.executeUpdate() > 0
        }
    }

    fun getAvailableTimeSlots(
        employeeId: Int,
        shopId: Int,
        dateStr: String,
        duration: Int,
        minimumLeadMinutes: Long = 0L,
    ): Array<String> {
        // Manager-controlled availability toggle: if employee is marked unavailable for the shop, no slots.
        if (!isEmployeeAvailable(shopId = shopId, employeeId = employeeId)) {
            return emptyArray()
        }

        val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
        val date = LocalDate.parse(dateStr, formatter)

        val defaultWorkStart = date.atTime(8, 0)
        val workEnd = date.atTime(23, 55)

        // Determine workStart depending on whether date is today (using shop's local timezone)
        val shopZoneForNow = java.time.ZoneId.of("Europe/Copenhagen")
        val now = LocalDateTime.now(shopZoneForNow)
        val workStart = if (date.isEqual(LocalDate.now(shopZoneForNow))) {
            // Apply lead time first, then round up to next 10-minute mark
            val earliestAllowed = now.plusMinutes(minimumLeadMinutes)
            val minute = earliestAllowed.minute
            val roundedMinute = ((minute + 9) / 10) * 10
            val adjustedNow = earliestAllowed.withMinute(0).withSecond(0).withNano(0).plusMinutes(roundedMinute.toLong())
            if (adjustedNow.isAfter(defaultWorkStart)) adjustedNow else defaultWorkStart
        } else {
            defaultWorkStart
        }

        val intervalMinutes = 10

        // Get all existing appointments for the employee on that day
        val appointments = mutableListOf<Pair<LocalDateTime, LocalDateTime>>()
        val shopZone = java.time.ZoneId.of("Europe/Copenhagen")
        val startOfDaySeconds = date.atStartOfDay(shopZone).toEpochSecond()
        val endOfDaySeconds = date.plusDays(1).atStartOfDay(shopZone).toEpochSecond()

        val startOfDay = startOfDaySeconds * 1000  // Convert to milliseconds
        val endOfDay = endOfDaySeconds * 1000      // Convert to milliseconds

        val query = """
        SELECT date_time, duration FROM appointments
        WHERE employee_id = ? AND shop_id = ? AND date_time >= ? AND date_time < ?
    """

        connection.prepareStatement(query).use { stmt ->
            stmt.setInt(1, employeeId)
            stmt.setInt(2, shopId)
            stmt.setLong(3, startOfDay)
            stmt.setLong(4, endOfDay)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                val startEpoch = rs.getLong("date_time")
                val apptStart = Instant.ofEpochMilli(startEpoch)
                    .atZone(java.time.ZoneId.of("Europe/Copenhagen"))
                    .toLocalDateTime()
                val apptEnd = apptStart.plusMinutes(rs.getInt("duration").toLong() + 5L)
                appointments.add(Pair(apptStart, apptEnd))
            }
        }

        // Generate slots
        val slotFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        val result = ArrayList<String>()
        var slot = workStart

        while (slot.plusMinutes(duration.toLong()) <= workEnd) {
            val slotEnd = slot.plusMinutes(duration.toLong())
            val conflicts = appointments.any { (apptStart, apptEnd) ->
                !(slotEnd <= apptStart || slot >= apptEnd)
            }
            if (!conflicts) {
                result.add(slot.format(slotFormatter))
            }
            slot = slot.plusMinutes(intervalMinutes.toLong())
        }

        return result.toTypedArray()
    }

    /**
     * Computes the intersection of available start-times across multiple therapists, where
     * each therapist can have a different duration.
     * @param minimumLeadMinutes Minimum minutes from now before the earliest bookable slot (0 = no restriction).
     */
    fun getAvailableTimeSlotsMulti(
        shopId: Int,
        dateStr: String,
        blocks: List<Pair<Int, Int>>,
        minimumLeadMinutes: Long = 0L,
    ): Array<String> {
        if (blocks.isEmpty()) return emptyArray()

        val (firstEmployeeId, firstDuration) = blocks.first()
        var common = getAvailableTimeSlots(firstEmployeeId, shopId, dateStr, firstDuration, minimumLeadMinutes).toMutableSet()

        for (i in 1 until blocks.size) {
            val (employeeId, duration) = blocks[i]
            val other = getAvailableTimeSlots(employeeId, shopId, dateStr, duration, minimumLeadMinutes).toSet()
            common.retainAll(other)
            if (common.isEmpty()) break
        }

        return common.sorted().toTypedArray()
    }

    // Summarized slots to avoid returning large lists
    fun getAvailableTimeSlotsSummary(employeeId: Int, shopId: Int, dateStr: String, duration: Int): String {
        val slots = getAvailableTimeSlots(employeeId, shopId, dateStr, duration)
        val count = slots.size
        val firstSlot: String = if (count > 0) {
            val s: String = slots[0]
            s.replace(" ", "T")
        } else "none"
        val lastSlot: String = if (count > 0) {
            val s: String = slots[count - 1]
            s.replace(" ", "T")
        } else "none"
        val result = StringBuilder()
        result.append(count.toString())
        result.append(" slots from ")
        result.append(firstSlot)
        result.append(" to ")
        result.append(lastSlot)
        return result.toString()
    }

    // Find common available slots across multiple therapists
    fun findJointAvailability(employeeIds: List<Int>, shopId: Int, dateStr: String, duration: Int): String {
        if (employeeIds.isEmpty()) return "0 slots from none to none"
        
        // Get slots for first therapist as baseline
        val firstSlots = getAvailableTimeSlots(employeeIds[0], shopId, dateStr, duration).toMutableSet()
        
        // Intersect with other therapists
        for (i in 1 until employeeIds.size) {
            val otherSlots = getAvailableTimeSlots(employeeIds[i], shopId, dateStr, duration).toSet()
            firstSlots.retainAll(otherSlots)
            if (firstSlots.isEmpty()) break
        }
        
        val sortedSlots = firstSlots.sorted()
        val count = sortedSlots.size
        val first = if (count > 0) sortedSlots[0].replace(" ", "T") else "none"
        val last = if (count > 0) sortedSlots[count - 1].replace(" ", "T") else "none"
        return "$count slots from $first to $last"
    }

    // Complete JSON result for therapist availability (avoiding Kotlin/Java interop issues)
    fun getTherapistAvailabilityResult(therapistId: Int, dateStr: String, duration: Int, shopId: Int): String {
        val slots = getAvailableTimeSlots(therapistId, shopId, dateStr, duration)
        val count = slots.size
        val firstSlot = if (count > 0) {
            val s = slots[0]
            s.replace(" ", "T")
        } else "none"
        val lastSlot = if (count > 0) {
            val s = slots[count - 1]
            s.replace(" ", "T")
        } else "none"
        
        val sb = StringBuilder()
        sb.append("{\"therapistId\":\"")
        sb.append(therapistId.toString())
        sb.append("\",\"dateIso\":\"")
        sb.append(dateStr)
        sb.append("\",\"durationMinutes\":")
        sb.append(duration.toString())
        sb.append(",\"available\":\"")
        sb.append(count.toString())
        sb.append(" slots from ")
        sb.append(firstSlot)
        sb.append(" to ")
        sb.append(lastSlot)
        sb.append("\"}")
        return sb.toString()
    }

    // =========================================================================
    // Mobile app accounts  (app_account table)
    // =========================================================================

    /**
     * Create or overwrite the mobile app login for a manager.
     * Used from WebAdmin "App login" controls.
     */
    fun setManagerAppAccount(managerId: Int, username: String, password: String) {
        val hash = BCrypt.hashpw(password, BCrypt.gensalt())
        val sql = """
            INSERT INTO app_account (ref_type, ref_id, username, password_hash, active)
            VALUES ('manager', ?, ?, ?, 1)
            ON CONFLICT(ref_type, ref_id) DO UPDATE SET
                username = excluded.username,
                password_hash = excluded.password_hash,
                active = 1
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, managerId)
            stmt.setString(2, username.trim())
            stmt.setString(3, hash)
            stmt.executeUpdate()
        }
    }

    /**
     * Create or overwrite the mobile app login for a shop.
     */
    fun setShopAppAccount(shopId: Int, username: String, password: String) {
        val hash = BCrypt.hashpw(password, BCrypt.gensalt())
        val sql = """
            INSERT INTO app_account (ref_type, ref_id, username, password_hash, active)
            VALUES ('shop', ?, ?, ?, 1)
            ON CONFLICT(ref_type, ref_id) DO UPDATE SET
                username = excluded.username,
                password_hash = excluded.password_hash,
                active = 1
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setString(2, username.trim())
            stmt.setString(3, hash)
            stmt.executeUpdate()
        }
    }

    /** Returns the stored username for a manager's app account, or null if not set. */
    fun getManagerAppAccountUsername(managerId: Int): String? {
        val sql = "SELECT username FROM app_account WHERE ref_type='manager' AND ref_id=? AND active=1 LIMIT 1"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, managerId)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getString("username") else null
        }
    }

    /** Returns the stored username for a shop's app account, or null if not set. */
    fun getShopAppAccountUsername(shopId: Int): String? {
        val sql = "SELECT username FROM app_account WHERE ref_type='shop' AND ref_id=? AND active=1 LIMIT 1"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getString("username") else null
        }
    }

    fun removeManagerAppAccount(managerId: Int) {
        connection.prepareStatement("UPDATE app_account SET active=0 WHERE ref_type='manager' AND ref_id=?").use { stmt ->
            stmt.setInt(1, managerId)
            stmt.executeUpdate()
        }
    }

    fun removeShopAppAccount(shopId: Int) {
        connection.prepareStatement("UPDATE app_account SET active=0 WHERE ref_type='shop' AND ref_id=?").use { stmt ->
            stmt.setInt(1, shopId)
            stmt.executeUpdate()
        }
    }

    /**
     * Authenticate against the dedicated app_account table.
     * Returns Pair(refType, refId) on success, null on failure.
     */
    fun authenticateAppAccount(username: String, password: String): Pair<String, Int>? {
        val sql = "SELECT ref_type, ref_id, password_hash FROM app_account WHERE username=? AND active=1 LIMIT 1"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, username.trim())
            val rs = stmt.executeQuery()
            if (rs.next()) {
                val hash = rs.getString("password_hash")
                if (BCrypt.checkpw(password, hash)) {
                    return Pair(rs.getString("ref_type"), rs.getInt("ref_id"))
                }
            }
        }
        return null
    }

    // ─── Token revocation ─────────────────────────────────────────────────────

    /**
     * Returns the current token_version for a given app_account row.
     * Used by the JWT validator to detect force-logged-out sessions.
     * Returns 0 if no active app_account row exists for this role+id
     * (e.g. fallback-authenticated managers that have no app_account row).
     */
    fun getAppAccountTokenVersion(refType: String, refId: Int): Int {
        val sql = "SELECT token_version FROM app_account WHERE ref_type=? AND ref_id=? LIMIT 1"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, refType)
            stmt.setInt(2, refId)
            val rs = stmt.executeQuery()
            return if (rs.next()) {
                try { rs.getInt("token_version") } catch (_: Exception) { 0 }
            } else 0
        }
    }

    /**
     * Increments token_version, instantly invalidating every JWT previously issued
     * for this app_account row.  The next API call from that phone gets a 401.
     *
     * Works for both active=1 and active=0 rows so a deactivated account can still
     * be force-logged-out defensively.
     */
    fun bumpAppAccountTokenVersion(refType: String, refId: Int) {
        connection.prepareStatement(
            "UPDATE app_account SET token_version = token_version + 1 WHERE ref_type=? AND ref_id=?"
        ).use { stmt ->
            stmt.setString(1, refType)
            stmt.setInt(2, refId)
            stmt.executeUpdate()
        }
    }

    // Complete JSON result for joint availability
    fun getJointAvailabilityResult(therapistIds: List<Int>, shopId: Int, dateStr: String, duration: Int): String {
        val availability = findJointAvailability(therapistIds, shopId, dateStr, duration)
        
        val sb = StringBuilder()
        sb.append("{\"therapistIds\":[")
        for (i in therapistIds.indices) {
            if (i > 0) sb.append(",")
            sb.append("\"")
            sb.append(therapistIds[i].toString())
            sb.append("\"")
        }
        sb.append("],\"dateIso\":\"")
        sb.append(dateStr)
        sb.append("\",\"durationMinutes\":")
        sb.append(duration.toString())
        sb.append(",\"available\":\"")
        sb.append(availability)
        sb.append("\"}")
        return sb.toString()
    }

    // =========================================================================
    // SMS message history
    // =========================================================================

    /**
     * Inserts an SMS record (outbound or inbound) and returns the new row id.
     * [customerId] stays null until a booking is confirmed.
     */
    fun insertSmsMessage(
        shopId: Int,
        customerId: Int?,
        counterpartyPhone: String,
        fromPhone: String,
        toPhone: String,
        body: String,
        direction: String,
        status: String,
        providerMessageSid: String? = null,
        errorMessage: String? = null,
    ): Int {
        val sql = """
            INSERT INTO sms_message
                (shop_id, customer_id, counterparty_phone, from_phone, to_phone,
                 body, direction, status, provider_message_sid, error_message, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            if (customerId != null) stmt.setInt(2, customerId) else stmt.setNull(2, java.sql.Types.INTEGER)
            stmt.setString(3, counterpartyPhone.trim())
            stmt.setString(4, fromPhone.trim())
            stmt.setString(5, toPhone.trim())
            stmt.setString(6, body)
            stmt.setString(7, direction)
            stmt.setString(8, status)
            stmt.setString(9, providerMessageSid)
            stmt.setString(10, errorMessage)
            stmt.setLong(11, System.currentTimeMillis())
            stmt.executeUpdate()
        }
        // Durable activity stamp. Hooked here rather than in the route handlers so no SMS path can
        // forget it; the customer row is what retention reads, long after this message is deleted.
        touchCustomerActivityByPhone(counterpartyPhone)
        connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            return if (rs.next()) rs.getInt(1) else -1
        }
    }

    /**
     * Inserts an INBOUND SMS with duplicate suppression. Returns the new row id, or
     * `null` if the message was suppressed as a duplicate.
     *
     * Two guards, both evaluated atomically inside a single SQL statement (safe under
     * SQLite's single-writer model, whether on one shared connection or a pool):
     *  - The partial UNIQUE index `idx_sms_provider_sid` blocks exact webhook retries
     *    (same MessageSid) — handled by `INSERT OR IGNORE`.
     *  - A content/time window blocks upstream/carrier double-delivery, where the same
     *    body arrives from the same number within [windowMs] but under a *different*
     *    provider sid — handled by the `WHERE NOT EXISTS` guard.
     */
    fun insertInboundSmsDeduped(
        shopId: Int,
        customerId: Int?,
        counterpartyPhone: String,
        fromPhone: String,
        toPhone: String,
        body: String,
        status: String,
        providerMessageSid: String?,
        windowMs: Long = 5_000,
    ): Int? {
        val now   = System.currentTimeMillis()
        val phone = counterpartyPhone.trim()
        val sql = """
            INSERT OR IGNORE INTO sms_message
                (shop_id, customer_id, counterparty_phone, from_phone, to_phone,
                 body, direction, status, provider_message_sid, error_message, created_at)
            SELECT ?, ?, ?, ?, ?, ?, 'inbound', ?, ?, NULL, ?
            WHERE NOT EXISTS (
                SELECT 1 FROM sms_message
                WHERE shop_id = ?
                  AND counterparty_phone = ?
                  AND body = ?
                  AND direction = 'inbound'
                  AND created_at >= ?
            )
        """.trimIndent()
        val inserted = connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            if (customerId != null) stmt.setInt(2, customerId) else stmt.setNull(2, java.sql.Types.INTEGER)
            stmt.setString(3, phone)
            stmt.setString(4, fromPhone.trim())
            stmt.setString(5, toPhone.trim())
            stmt.setString(6, body)
            stmt.setString(7, status)
            stmt.setString(8, providerMessageSid)
            stmt.setLong(9, now)
            stmt.setInt(10, shopId)
            stmt.setString(11, phone)
            stmt.setString(12, body)
            stmt.setLong(13, now - windowMs)
            stmt.executeUpdate()
        }
        if (inserted == 0) return null
        // A real inbound message (not a suppressed duplicate) is activity for the sender.
        touchCustomerActivityByPhone(phone, now)
        return connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            if (rs.next()) rs.getInt(1) else -1
        }
    }

    /** Result of a guarded outbound insert: the row id, and whether it was newly created. */
    data class OutboundInsert(val id: Int, val isNew: Boolean)

    /**
     * Inserts an OUTBOUND SMS unless an identical one (same shop, phone, body) was just
     * created within [windowMs] — this collapses accidental double-taps of "send" into a
     * single message and a single provider send. Returns the existing row id with
     * `isNew = false` when a recent duplicate is found, so the caller can skip the send.
     */
    fun insertOutboundSmsIfNotDuplicate(
        shopId: Int,
        customerId: Int?,
        counterpartyPhone: String,
        fromPhone: String,
        toPhone: String,
        body: String,
        status: String,
        windowMs: Long = 8_000,
    ): OutboundInsert {
        val now    = System.currentTimeMillis()
        val phone  = counterpartyPhone.trim()
        val cutoff = now - windowMs
        val sql = """
            INSERT INTO sms_message
                (shop_id, customer_id, counterparty_phone, from_phone, to_phone,
                 body, direction, status, provider_message_sid, error_message, created_at)
            SELECT ?, ?, ?, ?, ?, ?, 'outbound', ?, NULL, NULL, ?
            WHERE NOT EXISTS (
                SELECT 1 FROM sms_message
                WHERE shop_id = ?
                  AND counterparty_phone = ?
                  AND body = ?
                  AND direction = 'outbound'
                  AND created_at >= ?
            )
        """.trimIndent()
        val inserted = connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            if (customerId != null) stmt.setInt(2, customerId) else stmt.setNull(2, java.sql.Types.INTEGER)
            stmt.setString(3, phone)
            stmt.setString(4, fromPhone.trim())
            stmt.setString(5, toPhone.trim())
            stmt.setString(6, body)
            stmt.setString(7, status)
            stmt.setLong(8, now)
            stmt.setInt(9, shopId)
            stmt.setString(10, phone)
            stmt.setString(11, body)
            stmt.setLong(12, cutoff)
            stmt.executeUpdate()
        }
        if (inserted > 0) {
            // Us messaging a customer counts as contact, so it keeps their profile alive.
            touchCustomerActivityByPhone(phone, now)
            val id = connection.createStatement().use { s ->
                val rs = s.executeQuery("SELECT last_insert_rowid()")
                if (rs.next()) rs.getInt(1) else -1
            }
            return OutboundInsert(id, isNew = true)
        }
        // Duplicate: return the id of the recent identical row so the caller can respond with it.
        val existingId = connection.prepareStatement(
            """
            SELECT id FROM sms_message
            WHERE shop_id = ? AND counterparty_phone = ? AND body = ?
              AND direction = 'outbound' AND created_at >= ?
            ORDER BY created_at DESC LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setString(2, phone)
            stmt.setString(3, body)
            stmt.setLong(4, cutoff)
            val rs = stmt.executeQuery()
            if (rs.next()) rs.getInt(1) else -1
        }
        return OutboundInsert(existingId, isNew = false)
    }

    /** Updates the delivery status (and provider sid / error) of an SMS row after sending. */
    fun updateSmsStatus(id: Int, status: String, providerMessageSid: String?, errorMessage: String?) {
        val sql = """
            UPDATE sms_message
               SET status = ?, provider_message_sid = ?, error_message = ?
             WHERE id = ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, status)
            stmt.setString(2, providerMessageSid)
            stmt.setString(3, errorMessage)
            stmt.setInt(4, id)
            stmt.executeUpdate()
        }
    }

    /**
     * Newest still-open outbound row for [shopId] to [counterpartyPhone], for attaching a
     * chan_quectel delivery report to. Only rows created at/after [sinceMs] are considered, so a
     * late report can't retro-fail an unrelated older message to the same number.
     *
     * Matching is on the digits-only SUFFIX because the report carries the number exactly as the
     * modem dialled it ("51941736") while the row may hold it E.164-normalised ("+4551941736").
     * Comparing the last 8 digits (a full DK subscriber number) keeps those equivalent without
     * matching across different subscribers.
     *
     * Only 'queued'/'sent' rows are eligible: 'sent' here means "the driver accepted it", which is
     * precisely the state a report resolves. Returns null when nothing plausible matches.
     */
    fun findOpenOutboundSmsFor(shopId: Int, counterpartyPhone: String, sinceMs: Long): Int? {
        val digits = counterpartyPhone.filter { it.isDigit() }
        if (digits.length < 6) return null   // too short to identify a subscriber — don't guess
        val suffix = digits.takeLast(8)
        val sql = """
            SELECT id FROM sms_message
             WHERE shop_id = ? AND direction = 'outbound'
               AND status IN ('queued', 'sent')
               AND created_at >= ?
               AND replace(replace(replace(counterparty_phone, '+', ''), ' ', ''), '-', '') LIKE ?
             ORDER BY id DESC LIMIT 1
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setLong(2, sinceMs)
            stmt.setString(3, "%$suffix")
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt(1) else null
        }
    }

    /** Full thread for a shop + counterparty phone, oldest first. */
    fun getSmsThread(
        shopId: Int,
        counterpartyPhone: String,
        limit: Int = 200,
        /** When non-null, inbound messages are enriched with their cached translation into this language. */
        translateLang: String? = null,
    ): List<SmsMessage> {
        val sql = """
            SELECT id, shop_id, customer_id, counterparty_phone, from_phone, to_phone,
                   body, direction, status, provider_message_sid, error_message, created_at
            FROM sms_message
            WHERE shop_id = ? AND counterparty_phone = ?
            ORDER BY created_at ASC
            LIMIT ?
        """.trimIndent()
        val messages = connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setString(2, counterpartyPhone.trim())
            stmt.setInt(3, limit)
            buildSmsMessageList(stmt.executeQuery())
        }
        val lang = translateLang?.trim()?.takeIf { it.isNotBlank() } ?: return messages
        val translations = getSmsTranslations(messages.filter { it.direction == "inbound" }.map { it.id }, lang)
        if (translations.isEmpty()) return messages
        return messages.map { m ->
            if (m.direction == "inbound") m.copy(translatedBody = translations[m.id]) else m
        }
    }

    // ─── Inbound-SMS translation cache ───────────────────────────────────────
    // Each inbound message is translated at most once per target language. The original
    // sms_message.body is never modified; translations live here and are shown alongside.

    /** Cached translation of one message into [targetLang], or null if not yet computed. */
    fun getSmsTranslation(messageId: Int, targetLang: String): String? {
        connection.prepareStatement(
            "SELECT translated_body FROM sms_translation WHERE message_id = ? AND target_lang = ?"
        ).use { stmt ->
            stmt.setInt(1, messageId)
            stmt.setString(2, targetLang.trim())
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getString("translated_body") else null
        }
    }

    /** Batch lookup: message_id → translated_body for the given [targetLang]. */
    fun getSmsTranslations(messageIds: List<Int>, targetLang: String): Map<Int, String> {
        if (messageIds.isEmpty()) return emptyMap()
        val placeholders = messageIds.joinToString(",") { "?" }
        val sql = "SELECT message_id, translated_body FROM sms_translation " +
            "WHERE target_lang = ? AND message_id IN ($placeholders)"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, targetLang.trim())
            messageIds.forEachIndexed { i, id -> stmt.setInt(i + 2, id) }
            val rs = stmt.executeQuery()
            val out = HashMap<Int, String>()
            while (rs.next()) out[rs.getInt("message_id")] = rs.getString("translated_body")
            return out
        }
    }

    /** Store (or replace) the translation of [messageId] into [targetLang]. */
    fun upsertSmsTranslation(messageId: Int, targetLang: String, translatedBody: String) {
        connection.prepareStatement(
            """
            INSERT INTO sms_translation (message_id, target_lang, translated_body, created_at)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(message_id, target_lang) DO UPDATE SET
                translated_body = excluded.translated_body,
                created_at = excluded.created_at
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, messageId)
            stmt.setString(2, targetLang.trim())
            stmt.setString(3, translatedBody)
            stmt.setLong(4, System.currentTimeMillis())
            stmt.executeUpdate()
        }
    }

    /** Inbound messages in a thread that still lack a translation into [targetLang]. Used to lazily backfill. */
    fun getUntranslatedInboundSms(shopId: Int, counterpartyPhone: String, targetLang: String, limit: Int = 200): List<SmsMessage> {
        val sql = """
            SELECT m.id, m.shop_id, m.customer_id, m.counterparty_phone, m.from_phone, m.to_phone,
                   m.body, m.direction, m.status, m.provider_message_sid, m.error_message, m.created_at
            FROM sms_message m
            LEFT JOIN sms_translation t ON t.message_id = m.id AND t.target_lang = ?
            WHERE m.shop_id = ? AND m.counterparty_phone = ? AND m.direction = 'inbound'
                  AND m.body <> '' AND t.message_id IS NULL
            ORDER BY m.created_at DESC
            LIMIT ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, targetLang.trim())
            stmt.setInt(2, shopId)
            stmt.setString(3, counterpartyPhone.trim())
            stmt.setInt(4, limit)
            return buildSmsMessageList(stmt.executeQuery())
        }
    }

    /** One summary row per counterparty phone, ordered by most-recent message first. */
    fun getSmsConversations(shopId: Int, limit: Int = 50): List<SmsConversationSummary> {
        val sql = """
            SELECT m.counterparty_phone,
                   m.customer_id,
                   c.name  AS customer_name,
                   cs.name AS callapp_name,
                   m.body AS last_body,
                   m.direction AS last_direction,
                   m.created_at AS last_at,
                   COALESCE((
                       SELECT COUNT(*) FROM sms_message u
                       WHERE u.shop_id = m.shop_id
                         AND u.counterparty_phone = m.counterparty_phone
                         AND u.direction = 'inbound'
                         AND u.handled_at IS NULL
                   ), 0) AS unread_count
            FROM sms_message m
            LEFT JOIN customers c     ON c.id    = m.customer_id
            -- CallApp name via explicit customer_id first; otherwise one customer row by phone, the shop owner's row first; +owner_id keeps the lookup on the phone index
            LEFT JOIN customers cph   ON cph.id = COALESCE(
                          (SELECT MIN(x.id) FROM customers x WHERE x.phone = m.counterparty_phone
                              AND +x.owner_id = (SELECT owner_id FROM shops WHERE id = m.shop_id)),
                          (SELECT MIN(x.id) FROM customers x WHERE x.phone = m.counterparty_phone))
            LEFT JOIN customer_callapp_screening cs
                                      ON cs.customer_id = COALESCE(m.customer_id, cph.id) AND cs.found = 1
            WHERE m.shop_id = ?
              AND m.id = (
                  SELECT id FROM sms_message
                  WHERE shop_id = m.shop_id AND counterparty_phone = m.counterparty_phone
                  ORDER BY created_at DESC LIMIT 1
              )
            ORDER BY m.created_at DESC
            LIMIT ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setInt(2, limit)
            val rs = stmt.executeQuery()
            val result = mutableListOf<SmsConversationSummary>()
            while (rs.next()) {
                result += SmsConversationSummary(
                    counterpartyPhone = rs.getString("counterparty_phone"),
                    customerId  = rs.getInt("customer_id").takeIf { !rs.wasNull() },
                    customerName = rs.getString("customer_name")?.trim()?.takeIf { it.isNotBlank() },
                    callappName = rs.getString("callapp_name")?.trim()?.takeIf { it.isNotBlank() },
                    lastBody    = rs.getString("last_body") ?: "",
                    lastDirection = rs.getString("last_direction") ?: "outbound",
                    lastAt      = rs.getLong("last_at"),
                    unreadCount = rs.getInt("unread_count"),
                )
            }
            return result
        }
    }

    /** Mark all unhandled inbound messages in a conversation as handled (read). */
    fun markSmsConversationHandled(shopId: Int, counterpartyPhone: String) {
        val sql = """
            UPDATE sms_message SET handled_at = ?
            WHERE shop_id = ? AND counterparty_phone = ?
              AND direction = 'inbound' AND handled_at IS NULL
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, System.currentTimeMillis())
            stmt.setInt(2, shopId)
            stmt.setString(3, counterpartyPhone.trim())
            stmt.executeUpdate()
        }
    }

    /** Total count of unhandled inbound SMS messages across a set of shops. */
    fun getUnhandledSmsCount(shopIds: List<Int>): Int {
        if (shopIds.isEmpty()) return 0
        val placeholders = shopIds.joinToString(",") { "?" }
        val sql = """
            SELECT COUNT(*) FROM sms_message
            WHERE shop_id IN ($placeholders)
              AND direction = 'inbound'
              AND handled_at IS NULL
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            shopIds.forEachIndexed { i, id -> stmt.setInt(i + 1, id) }
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt(1) else 0
        }
    }

    /** One summary row per conversation across the given shops — ALL conversations, unread count may be 0. */
    fun getAllSmsConversationsAcrossShops(shopIds: List<Int>): List<SmsUnhandledNotification> {
        if (shopIds.isEmpty()) return emptyList()
        val placeholders = shopIds.joinToString(",") { "?" }
        val sql = """
            SELECT m.shop_id,
                   ${shopDisplayNameSql("s")} AS shop_name,
                   m.counterparty_phone,
                   m.customer_id,
                   c.name   AS customer_name,
                   cs.name  AS callapp_name,
                   m.body   AS last_body,
                   m.created_at AS last_at,
                   EXISTS (SELECT 1 FROM customers x WHERE x.phone = m.counterparty_phone AND x.starred_at IS NOT NULL
                           AND (+x.owner_id = (SELECT owner_id FROM shops WHERE id = m.shop_id) OR x.owner_id IS NULL)) AS starred,
                   (SELECT COUNT(*) FROM sms_message u
                    WHERE u.shop_id = m.shop_id
                      AND u.counterparty_phone = m.counterparty_phone
                      AND u.direction = 'inbound'
                      AND u.handled_at IS NULL) AS unread_count
            FROM sms_message m
            JOIN shops s ON s.id = m.shop_id
            LEFT JOIN customers c   ON c.id = m.customer_id
            LEFT JOIN customers cph ON cph.id = COALESCE(
                          (SELECT MIN(x.id) FROM customers x WHERE x.phone = m.counterparty_phone
                              AND +x.owner_id = (SELECT owner_id FROM shops WHERE id = m.shop_id)),
                          (SELECT MIN(x.id) FROM customers x WHERE x.phone = m.counterparty_phone))
            LEFT JOIN customer_callapp_screening cs
                                    ON cs.customer_id = COALESCE(m.customer_id, cph.id) AND cs.found = 1
            WHERE m.shop_id IN ($placeholders)
              AND m.id = (
                  SELECT id FROM sms_message
                  WHERE shop_id = m.shop_id AND counterparty_phone = m.counterparty_phone
                  ORDER BY created_at DESC LIMIT 1
              )
            ORDER BY unread_count DESC, m.created_at DESC
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            shopIds.forEachIndexed { i, id -> stmt.setInt(i + 1, id) }
            val rs = stmt.executeQuery()
            val result = mutableListOf<SmsUnhandledNotification>()
            while (rs.next()) {
                result += SmsUnhandledNotification(
                    shopId      = rs.getInt("shop_id"),
                    shopName    = rs.getString("shop_name") ?: "",
                    counterpartyPhone = rs.getString("counterparty_phone"),
                    customerId  = rs.getInt("customer_id").takeIf { !rs.wasNull() },
                    customerName = rs.getString("customer_name")?.trim()?.takeIf { it.isNotBlank() },
                    callappName  = rs.getString("callapp_name")?.trim()?.takeIf { it.isNotBlank() },
                    lastBody    = rs.getString("last_body") ?: "",
                    lastAt      = rs.getLong("last_at"),
                    unreadCount = rs.getInt("unread_count"),
                    starred     = rs.getInt("starred") != 0,
                )
            }
            return result
        }
    }

    // ─── Search (SMS + calls, across the caller's shops) ─────────────────────

    /** Digits only — lets a search for "51941736" match a stored "+4551941736". */
    private fun digitsOf(q: String): String = q.filter { it.isDigit() }

    /**
     * Digits to match a phone by. Numbers are stored E.164 ("+45########"), but users type them
     * many ways — "0045 …", "+45 …", or just the local 8 digits. Matching the last 8 digits (the
     * Danish national number) makes all of those forms find the same contact.
     */
    private fun phoneMatchDigits(q: String): String? {
        val d = digitsOf(q)
        if (d.isEmpty()) return null
        return if (d.length > 8) d.takeLast(8) else d
    }

    /**
     * SMS messages whose original body OR cached translation matches [q]. Used to jump to a
     * specific message inside a thread. Newest first, capped at [limit].
     */
    fun searchSmsMessages(shopIds: List<Int>, q: String, limit: Int = 50): List<SmsSearchHit> {
        if (shopIds.isEmpty() || q.isBlank()) return emptyList()
        val ph = shopIds.joinToString(",") { "?" }
        val like = "%$q%"
        val sql = """
            SELECT m.id, m.shop_id, ${shopDisplayNameSql("sh")} AS shop_name, m.counterparty_phone, m.customer_id,
                   c.name AS customer_name, cs.name AS callapp_name,
                   m.direction, m.body, m.created_at,
                   EXISTS (SELECT 1 FROM customers x WHERE x.phone = m.counterparty_phone AND x.starred_at IS NOT NULL
                           AND (+x.owner_id = (SELECT owner_id FROM shops WHERE id = m.shop_id) OR x.owner_id IS NULL)) AS starred,
                   (SELECT tr.translated_body FROM sms_translation tr WHERE tr.message_id = m.id LIMIT 1) AS translated_body
            FROM sms_message m
            LEFT JOIN shops sh      ON sh.id = m.shop_id
            LEFT JOIN customers c   ON c.id = m.customer_id
            LEFT JOIN customers cph ON cph.id = COALESCE(
                          (SELECT MIN(x.id) FROM customers x WHERE x.phone = m.counterparty_phone
                              AND +x.owner_id = (SELECT owner_id FROM shops WHERE id = m.shop_id)),
                          (SELECT MIN(x.id) FROM customers x WHERE x.phone = m.counterparty_phone))
            LEFT JOIN customer_callapp_screening cs
                                    ON cs.customer_id = COALESCE(m.customer_id, cph.id) AND cs.found = 1
            WHERE m.shop_id IN ($ph)
              AND ( m.body LIKE ?
                    OR EXISTS (SELECT 1 FROM sms_translation t2 WHERE t2.message_id = m.id AND t2.translated_body LIKE ?) )
            ORDER BY m.created_at DESC
            LIMIT ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            var i = 1
            shopIds.forEach { stmt.setInt(i++, it) }
            stmt.setString(i++, like)
            stmt.setString(i++, like)
            stmt.setInt(i, limit)
            val rs = stmt.executeQuery()
            val out = mutableListOf<SmsSearchHit>()
            while (rs.next()) {
                out += SmsSearchHit(
                    messageId = rs.getInt("id"),
                    shopId = rs.getInt("shop_id"),
                    shopName = rs.getString("shop_name")?.trim()?.takeIf { it.isNotBlank() },
                    counterpartyPhone = rs.getString("counterparty_phone"),
                    customerId = rs.getInt("customer_id").takeIf { !rs.wasNull() },
                    customerName = rs.getString("customer_name")?.trim()?.takeIf { it.isNotBlank() },
                    callappName = rs.getString("callapp_name")?.trim()?.takeIf { it.isNotBlank() },
                    direction = rs.getString("direction") ?: "inbound",
                    body = rs.getString("body") ?: "",
                    translatedBody = rs.getString("translated_body")?.trim()?.takeIf { it.isNotBlank() },
                    createdAt = rs.getLong("created_at"),
                    starred = rs.getInt("starred") != 0,
                )
            }
            return out
        }
    }

    /** Conversations whose counterparty name or number matches [q] (one row per thread, newest first). */
    fun searchSmsThreads(shopIds: List<Int>, q: String, limit: Int = 50): List<SmsThreadHit> {
        if (shopIds.isEmpty() || q.isBlank()) return emptyList()
        val ph = shopIds.joinToString(",") { "?" }
        val like = "%$q%"
        val phoneLike = phoneMatchDigits(q)?.let { "%$it%" }
        val sql = """
            SELECT m.shop_id, ${shopDisplayNameSql("sh")} AS shop_name, m.counterparty_phone, m.customer_id,
                   c.name AS customer_name, cs.name AS callapp_name,
                   m.body AS last_body, m.created_at AS last_at,
                   EXISTS (SELECT 1 FROM customers x WHERE x.phone = m.counterparty_phone AND x.starred_at IS NOT NULL
                           AND (+x.owner_id = (SELECT owner_id FROM shops WHERE id = m.shop_id) OR x.owner_id IS NULL)) AS starred
            FROM sms_message m
            LEFT JOIN shops sh      ON sh.id = m.shop_id
            LEFT JOIN customers c   ON c.id = m.customer_id
            LEFT JOIN customers cph ON cph.id = COALESCE(
                          (SELECT MIN(x.id) FROM customers x WHERE x.phone = m.counterparty_phone
                              AND +x.owner_id = (SELECT owner_id FROM shops WHERE id = m.shop_id)),
                          (SELECT MIN(x.id) FROM customers x WHERE x.phone = m.counterparty_phone))
            LEFT JOIN customer_callapp_screening cs
                                    ON cs.customer_id = COALESCE(m.customer_id, cph.id) AND cs.found = 1
            WHERE m.shop_id IN ($ph)
              AND m.id = (SELECT id FROM sms_message WHERE shop_id = m.shop_id
                          AND counterparty_phone = m.counterparty_phone ORDER BY created_at DESC LIMIT 1)
              AND ( c.name LIKE ? OR cs.name LIKE ?
                    OR (? IS NOT NULL AND m.counterparty_phone LIKE ?) )
            ORDER BY m.created_at DESC
            LIMIT ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            var i = 1
            shopIds.forEach { stmt.setInt(i++, it) }
            stmt.setString(i++, like)
            stmt.setString(i++, like)
            stmt.setString(i++, phoneLike)
            stmt.setString(i++, phoneLike ?: "")
            stmt.setInt(i, limit)
            val rs = stmt.executeQuery()
            val out = mutableListOf<SmsThreadHit>()
            while (rs.next()) {
                out += SmsThreadHit(
                    shopId = rs.getInt("shop_id"),
                    shopName = rs.getString("shop_name")?.trim()?.takeIf { it.isNotBlank() },
                    counterpartyPhone = rs.getString("counterparty_phone"),
                    customerId = rs.getInt("customer_id").takeIf { !rs.wasNull() },
                    customerName = rs.getString("customer_name")?.trim()?.takeIf { it.isNotBlank() },
                    callappName = rs.getString("callapp_name")?.trim()?.takeIf { it.isNotBlank() },
                    lastBody = rs.getString("last_body") ?: "",
                    lastAt = rs.getLong("last_at"),
                    starred = rs.getInt("starred") != 0,
                )
            }
            return out
        }
    }

    /** Calls whose counterparty name or number matches [q] (newest first, capped at [limit]). */
    fun searchCalls(shopIds: List<Int>, q: String, limit: Int = 50): List<VoiceCallRecord> {
        if (shopIds.isEmpty() || q.isBlank()) return emptyList()
        val ph = shopIds.joinToString(",") { "?" }
        val like = "%$q%"
        val phoneLike = phoneMatchDigits(q)?.let { "%$it%" }
        val sql = """
            $CALL_SELECT
            WHERE vc.shop_id IN ($ph)
              AND ( c.name LIKE ? OR cs.name LIKE ?
                    OR (? IS NOT NULL AND vc.from_phone LIKE ?) )
            ORDER BY vc.started_at DESC
            LIMIT ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            var i = 1
            shopIds.forEach { stmt.setInt(i++, it) }
            stmt.setString(i++, like)
            stmt.setString(i++, like)
            stmt.setString(i++, phoneLike)
            stmt.setString(i++, phoneLike ?: "")
            stmt.setInt(i, limit)
            return buildCallRecordList(stmt.executeQuery())
        }
    }

    /** One summary row per unhandled conversation, across the given shops. */
    fun getUnhandledSmsNotifications(shopIds: List<Int>): List<SmsUnhandledNotification> {
        if (shopIds.isEmpty()) return emptyList()
        val placeholders = shopIds.joinToString(",") { "?" }
        val sql = """
            SELECT m.shop_id,
                   ${shopDisplayNameSql("s")} AS shop_name,
                   m.counterparty_phone,
                   m.customer_id,
                   c.name   AS customer_name,
                   cs.name  AS callapp_name,
                   m.body   AS last_body,
                   m.created_at AS last_at,
                   EXISTS (SELECT 1 FROM customers x WHERE x.phone = m.counterparty_phone AND x.starred_at IS NOT NULL
                           AND (+x.owner_id = (SELECT owner_id FROM shops WHERE id = m.shop_id) OR x.owner_id IS NULL)) AS starred,
                   (SELECT COUNT(*) FROM sms_message u
                    WHERE u.shop_id = m.shop_id
                      AND u.counterparty_phone = m.counterparty_phone
                      AND u.direction = 'inbound'
                      AND u.handled_at IS NULL) AS unread_count
            FROM sms_message m
            JOIN shops s ON s.id = m.shop_id
            LEFT JOIN customers c   ON c.id = m.customer_id
            LEFT JOIN customers cph ON cph.id = COALESCE(
                          (SELECT MIN(x.id) FROM customers x WHERE x.phone = m.counterparty_phone
                              AND +x.owner_id = (SELECT owner_id FROM shops WHERE id = m.shop_id)),
                          (SELECT MIN(x.id) FROM customers x WHERE x.phone = m.counterparty_phone))
            LEFT JOIN customer_callapp_screening cs
                                    ON cs.customer_id = COALESCE(m.customer_id, cph.id) AND cs.found = 1
            WHERE m.shop_id IN ($placeholders)
              AND m.id = (
                  SELECT id FROM sms_message
                  WHERE shop_id = m.shop_id AND counterparty_phone = m.counterparty_phone
                  ORDER BY created_at DESC LIMIT 1
              )
              AND EXISTS (
                  SELECT 1 FROM sms_message u
                  WHERE u.shop_id = m.shop_id
                    AND u.counterparty_phone = m.counterparty_phone
                    AND u.direction = 'inbound'
                    AND u.handled_at IS NULL
              )
            ORDER BY m.created_at DESC
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            shopIds.forEachIndexed { i, id -> stmt.setInt(i + 1, id) }
            val rs = stmt.executeQuery()
            val result = mutableListOf<SmsUnhandledNotification>()
            while (rs.next()) {
                result += SmsUnhandledNotification(
                    shopId      = rs.getInt("shop_id"),
                    shopName    = rs.getString("shop_name") ?: "",
                    counterpartyPhone = rs.getString("counterparty_phone"),
                    customerId  = rs.getInt("customer_id").takeIf { !rs.wasNull() },
                    customerName = rs.getString("customer_name")?.trim()?.takeIf { it.isNotBlank() },
                    callappName  = rs.getString("callapp_name")?.trim()?.takeIf { it.isNotBlank() },
                    lastBody    = rs.getString("last_body") ?: "",
                    lastAt      = rs.getLong("last_at"),
                    unreadCount = rs.getInt("unread_count"),
                    starred     = rs.getInt("starred") != 0,
                )
            }
            return result
        }
    }

    /**
     * One-time backfill: finds every (shop_id, counterparty_phone) pair in sms_messages that has
     * no customer_id yet, auto-creates a customer record for each unique phone number, and links
     * all their messages.  Safe to call on every startup — ensureCustomerByPhone is idempotent
     * and the UPDATE only touches rows that are still unlinked.
     */
    fun backfillSmsCustomers() {
        val selectSql = """
            SELECT DISTINCT shop_id, counterparty_phone
            FROM sms_message
            WHERE customer_id IS NULL AND counterparty_phone != ''
        """.trimIndent()
        var linked = 0
        connection.prepareStatement(selectSql).use { stmt ->
            val rs = stmt.executeQuery()
            while (rs.next()) {
                val shopId = rs.getInt("shop_id")
                val phone  = rs.getString("counterparty_phone")
                val cid    = ensureCustomerByPhone(phone, shopId)
                linkSmsMessagesToCustomer(shopId, phone, cid)
                linked++
            }
        }
        if (linked > 0) println("[DB] backfillSmsCustomers: linked $linked phone(s) to customer records.")
    }

    /** Retroactively link existing sms_message rows to a customer once created. */
    fun linkSmsMessagesToCustomer(shopId: Int, phone: String, customerId: Int) {
        val sql = """
            UPDATE sms_message SET customer_id = ?
            WHERE shop_id = ? AND counterparty_phone = ? AND customer_id IS NULL
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, customerId)
            stmt.setInt(2, shopId)
            stmt.setString(3, phone.trim())
            stmt.executeUpdate()
        }
    }

    // =========================================================================
    // CallApp screening cache
    // =========================================================================

    /** Read the cached screening result for a customer, or null if not yet screened. */
    fun getCustomerCallAppScreening(customerId: Int): CustomerCallAppScreening? {
        val sql = """
            SELECT customer_id, found, name, priority, api_status, api_message,
                   api_timestamp, raw_json, error, screened_at,
                   COALESCE(failure_count, 0) AS failure_count,
                   next_retry_at
            FROM customer_callapp_screening WHERE customer_id = ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, customerId)
            val rs = stmt.executeQuery()
            if (!rs.next()) return null
            return CustomerCallAppScreening(
                customerId   = rs.getInt("customer_id"),
                found        = rs.getInt("found") != 0,
                name         = rs.getString("name"),
                priority     = rs.getInt("priority").takeIf { !rs.wasNull() },
                apiStatus    = rs.getInt("api_status") != 0,
                apiMessage   = rs.getString("api_message"),
                apiTimestamp = rs.getLong("api_timestamp").takeIf { !rs.wasNull() },
                rawJson      = rs.getString("raw_json"),
                error        = rs.getString("error"),
                screenedAt   = rs.getLong("screened_at"),
                failureCount = rs.getInt("failure_count"),
                nextRetryAt  = rs.getLong("next_retry_at").takeIf { !rs.wasNull() },
            )
        }
    }

    /**
     * Store a successful CallApp lookup result (insert or overwrite).
     * Resets failure_count and next_retry_at so the row is treated as healthy.
     */
    fun upsertCustomerCallAppScreening(
        customerId: Int,
        result: callapp.CallAppLookupResult,
        screenedAt: Long = System.currentTimeMillis(),
    ) {
        val sql = """
            INSERT INTO customer_callapp_screening
                (customer_id, found, name, priority, api_status, api_message, api_timestamp,
                 raw_json, error, screened_at, failure_count, next_retry_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, 0, NULL)
            ON CONFLICT(customer_id) DO UPDATE SET
                found         = excluded.found,
                name          = excluded.name,
                priority      = excluded.priority,
                api_status    = excluded.api_status,
                api_message   = excluded.api_message,
                api_timestamp = excluded.api_timestamp,
                raw_json      = excluded.raw_json,
                error         = NULL,
                screened_at   = excluded.screened_at,
                failure_count = 0,
                next_retry_at = NULL
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, customerId)
            stmt.setInt(2, if (result.found) 1 else 0)
            stmt.setString(3, result.name)
            if (result.priority != null) stmt.setInt(4, result.priority) else stmt.setNull(4, java.sql.Types.INTEGER)
            stmt.setInt(5, if (result.status) 1 else 0)
            stmt.setString(6, result.message)
            if (result.timestamp != null) stmt.setLong(7, result.timestamp) else stmt.setNull(7, java.sql.Types.INTEGER)
            stmt.setString(8, result.rawJson)
            stmt.setLong(9, screenedAt)
            stmt.executeUpdate()
        }
    }

    /**
     * Store a screening error (network timeout, HTTP error, etc.).
     *
     * Key robustness properties:
     * - Preserves any existing [name] from a previous successful lookup (does NOT erase it).
     * - Increments failure_count.
     * - Sets next_retry_at using exponential backoff: 1h → 2h → 4h → 8h → ... capped at 24h.
     */
    fun upsertCustomerCallAppScreeningError(
        customerId: Int,
        error: String,
        screenedAt: Long = System.currentTimeMillis(),
    ) {
        // Determine current failure count to compute backoff; default to 0 if no row yet.
        val currentFailures = getCustomerCallAppScreening(customerId)?.failureCount ?: 0
        val newFailures = currentFailures + 1
        // Backoff: 2^newFailures hours, capped at 24h
        // 2^n hours, guarded against bit-shift overflow. After several failures widen the cap from
        // 24h to 7 days so a persistently-failing number retries ~weekly, not daily forever
        // (RapidAPI quota hygiene). It is never excluded — it still retries and self-heals.
        val shiftHours = 1L shl minOf(newFailures, 20)
        val capMs = if (newFailures >= 6) 7L * 24L * 60L * 60L * 1000L else 24L * 60L * 60L * 1000L
        val backoffMs = minOf(shiftHours * 60L * 60L * 1000L, capMs)
        val nextRetryAt = screenedAt + backoffMs

        val sql = """
            INSERT INTO customer_callapp_screening
                (customer_id, found, name, priority, api_status, api_message, api_timestamp,
                 raw_json, error, screened_at, failure_count, next_retry_at)
            VALUES (?, 0, NULL, NULL, 0, NULL, NULL, NULL, ?, ?, ?, ?)
            ON CONFLICT(customer_id) DO UPDATE SET
                -- Intentionally NOT overwriting 'found', 'name', 'priority' — keep last good data.
                api_status    = 0,
                api_message   = NULL,
                api_timestamp = NULL,
                raw_json      = NULL,
                error         = excluded.error,
                screened_at   = excluded.screened_at,
                failure_count = excluded.failure_count,
                next_retry_at = excluded.next_retry_at
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, customerId)
            stmt.setString(2, error.take(500))
            stmt.setLong(3, screenedAt)
            stmt.setInt(4, newFailures)
            stmt.setLong(5, nextRetryAt)
            stmt.executeUpdate()
        }
    }

    /**
     * Returns customers that need a CallApp lookup:
     * - Never screened (no row).
     * - Previously found (found=1) row older than [maxAgeMs] (default 365 days) — a name for a
     *   given number essentially never changes, and the refresh is billed per request: at the old
     *   30-day default, refreshing 1370 customers cost ~1370 requests/month on a 1500/month plan.
     * - Previously not-found (found=0, no error) row older than [notFoundMaxAgeMs] (default
     *   30 days) — the person may since have added themselves to CallApp, but retrying every
     *   3 days (the old default) cost 10 requests/month each.
     * - Failed row whose [next_retry_at] has passed (exponential backoff).
     *
     * Ordered ASC so oldest customers are processed first.
     */
    fun getCustomersNeedingCallAppScreening(
        maxAgeMs: Long         = 365L * 24 * 60 * 60 * 1000, // 365 days for found=1 entries
        notFoundMaxAgeMs: Long =  30L * 24 * 60 * 60 * 1000, //  30 days for found=0 entries
        limit: Int = 50,
    ): List<Customer> {
        val now              = System.currentTimeMillis()
        val foundCutoff      = now - maxAgeMs
        val notFoundCutoff   = now - notFoundMaxAgeMs
        val sql = """
            SELECT c.id, c.phone, c.name, c.status, c.payment, c.language
            FROM customers c
            LEFT JOIN customer_callapp_screening s ON s.customer_id = c.id
            WHERE c.phone IS NOT NULL AND c.phone != ''
              AND (
                s.customer_id IS NULL                                            -- never screened
                OR (s.error IS NULL AND s.found = 1 AND s.screened_at < ?)      -- stale hit  (>30 days)
                OR (s.error IS NULL AND s.found = 0 AND s.screened_at < ?)      -- stale miss (> 3 days) — retry sooner
                OR (s.error IS NOT NULL AND (s.next_retry_at IS NULL OR s.next_retry_at <= ?))  -- backoff elapsed
              )
            ORDER BY c.id ASC
            LIMIT ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, foundCutoff)
            stmt.setLong(2, notFoundCutoff)
            stmt.setLong(3, now)
            stmt.setInt(4, limit)
            val rs = stmt.executeQuery()
            val result = mutableListOf<Customer>()
            while (rs.next()) {
                result += Customer(
                    id       = rs.getInt("id"),
                    phone    = rs.getString("phone") ?: "",
                    name     = rs.getString("name") ?: "",
                    status   = rs.getString("status") ?: "",
                    payment  = rs.getInt("payment"),
                    language = rs.getInt("language"),
                )
            }
            return result
        }
    }

    /**
     * One-time repair for the 2026-10-04 quota incident.
     *
     * Before the fix, a non-2xx HTTP response was cached through the *success* path, which stored
     * `found = 0, error = NULL` and overwrote `name` with NULL. Those rows are not answers — the
     * request was rejected, never served — so they are deleted outright, which makes the customer
     * look never-screened and earns a fresh lookup instead of a 30-day wait behind wrong data.
     *
     * They are identified exactly: `api_message` is the synthetic `"HTTP <code>: …"` string that
     * only that code path ever wrote. A genuine answer carries `"Success"` or the API's own
     * `"Invalid phone number or data not found."`, so neither can be caught here.
     *
     * Idempotent, and after the fix no new such rows can be created, so this returns 0 forever
     * after the first run.
     *
     * @return the number of mis-filed rejection rows removed.
     */
    fun deleteMisfiledHttpErrorScreenings(): Int {
        val sql = """
            DELETE FROM customer_callapp_screening
            WHERE error IS NULL AND found = 0 AND api_message LIKE 'HTTP %'
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            return stmt.executeUpdate()
        }
    }

    /**
     * Deletes screening rows whose customer no longer exists.
     *
     * The table has no FK cascade, so deleting a customer (data retention) leaves the row behind.
     * Harmless, but they accumulate and make the cache row count disagree with the customer count,
     * which is confusing when auditing quota use.
     *
     * @return the number of orphan rows removed.
     */
    fun deleteOrphanCallAppScreeningRows(): Int {
        val sql = """
            DELETE FROM customer_callapp_screening
            WHERE customer_id NOT IN (SELECT id FROM customers)
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            return stmt.executeUpdate()
        }
    }

    private fun buildSmsMessageList(rs: java.sql.ResultSet): List<SmsMessage> {
        val result = mutableListOf<SmsMessage>()
        while (rs.next()) {
            result += SmsMessage(
                id = rs.getInt("id"),
                shopId = rs.getInt("shop_id"),
                customerId = rs.getInt("customer_id").takeIf { !rs.wasNull() },
                counterpartyPhone = rs.getString("counterparty_phone"),
                fromPhone = rs.getString("from_phone"),
                toPhone = rs.getString("to_phone"),
                body = rs.getString("body") ?: "",
                direction = rs.getString("direction"),
                status = rs.getString("status"),
                providerMessageSid = rs.getString("provider_message_sid"),
                errorMessage = rs.getString("error_message"),
                createdAt = rs.getLong("created_at"),
            )
        }
        return result
    }

    // =========================================================================
    // Communication history queries (for admin view)
    // =========================================================================

    /** SMS messages for a customer — matched by customer_id OR counterparty_phone. */
    fun getSmsMessagesForCustomer(customerId: Int, phone: String, limit: Int = 100): List<SmsMessage> {
        val sql = """
            SELECT id, shop_id, customer_id, counterparty_phone, from_phone, to_phone,
                   body, direction, status, provider_message_sid, error_message, created_at
            FROM sms_message
            WHERE customer_id = ? OR counterparty_phone = ?
            ORDER BY created_at DESC
            LIMIT ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, customerId)
            stmt.setString(2, phone.trim())
            stmt.setInt(3, limit)
            return buildSmsMessageList(stmt.executeQuery())
        }
    }

    /**
     * Delete all SMS messages for a customer (matched by customer_id OR counterparty_phone).
     * Returns number of rows deleted.
     */
    fun clearSmsForCustomer(customerId: Int, phone: String): Int {
        // Collect matching IDs first
        val ids = mutableListOf<Int>()
        connection.prepareStatement(
            "SELECT id FROM sms_message WHERE customer_id = ? OR counterparty_phone = ?"
        ).use { stmt ->
            stmt.setInt(1, customerId)
            stmt.setString(2, phone.trim())
            val rs = stmt.executeQuery()
            while (rs.next()) ids += rs.getInt("id")
        }
        if (ids.isEmpty()) return 0
        val ph = ids.joinToString(",") { "?" }
        return connection.prepareStatement("DELETE FROM sms_message WHERE id IN ($ph)").use { s ->
            ids.forEachIndexed { i, id -> s.setInt(i + 1, id) }
            s.executeUpdate()
        }
    }

    /**
     * Delete all ended (is_active = 0) voice calls for a customer (matched by customer_id OR from_phone).
     * Active calls are never deleted.
     * Returns number of call rows deleted.
     */
    fun clearCallsForCustomer(customerId: Int, phone: String): Int {
        // Collect ended call IDs
        val ids = mutableListOf<Int>()
        connection.prepareStatement(
            "SELECT id FROM voice_call WHERE is_active = 0 AND (customer_id = ? OR from_phone = ?)"
        ).use { stmt ->
            stmt.setInt(1, customerId)
            stmt.setString(2, phone.trim())
            val rs = stmt.executeQuery()
            while (rs.next()) ids += rs.getInt("id")
        }
        if (ids.isEmpty()) return 0
        val ph = ids.joinToString(",") { "?" }
        // Delete events first (FK)
        connection.prepareStatement("DELETE FROM voice_call_event WHERE call_id IN ($ph)").use { s ->
            ids.forEachIndexed { i, id -> s.setInt(i + 1, id) }
            s.executeUpdate()
        }
        return connection.prepareStatement("DELETE FROM voice_call WHERE id IN ($ph)").use { s ->
            ids.forEachIndexed { i, id -> s.setInt(i + 1, id) }
            s.executeUpdate()
        }
    }

    /** Voice calls for a customer — matched by customer_id OR from_phone. */
    fun getVoiceCallsForCustomer(customerId: Int, phone: String, limit: Int = 100): List<VoiceCallRecord> {
        val sql = "$CALL_SELECT WHERE (vc.customer_id = ? OR vc.from_phone = ?) ORDER BY vc.started_at DESC LIMIT ?"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, customerId)
            stmt.setString(2, phone.trim())
            stmt.setInt(3, limit)
            return buildCallRecordList(stmt.executeQuery())
        }
    }

    // =========================================================================
    // Data-retention cleanup
    // =========================================================================

    /**
     * Deletes SMS messages and ended voice calls older than each shop's
     * [ShopVoiceConfig.communicationRetentionDays].
     * Active calls (is_active = 1) are never deleted.
     * Returns total rows deleted.
     */
    fun deleteExpiredCommunications(): Int {
        val shops = getAllShops()
        var total = 0
        val now = System.currentTimeMillis()

        for (shop in shops) {
            val config = getShopVoiceConfig(shop.id)
            val cutoffMs = now - config.communicationRetentionDays * 24L * 60 * 60 * 1000

            // Delete old SMS
            val smsDeleted = connection.prepareStatement(
                "DELETE FROM sms_message WHERE shop_id = ? AND created_at < ?"
            ).use { s -> s.setInt(1, shop.id); s.setLong(2, cutoffMs); s.executeUpdate() }

            // Collect old ended call IDs for FK-safe deletion
            val oldCallIds = mutableListOf<Int>()
            connection.prepareStatement(
                "SELECT id FROM voice_call WHERE shop_id = ? AND is_active = 0 AND started_at < ?"
            ).use { s ->
                s.setInt(1, shop.id); s.setLong(2, cutoffMs)
                val rs = s.executeQuery(); while (rs.next()) oldCallIds += rs.getInt("id")
            }

            var callsDeleted = 0
            if (oldCallIds.isNotEmpty()) {
                val ph = oldCallIds.joinToString(",") { "?" }
                connection.prepareStatement("DELETE FROM voice_call_event WHERE call_id IN ($ph)").use { s ->
                    oldCallIds.forEachIndexed { i, id -> s.setInt(i + 1, id) }; s.executeUpdate()
                }
                connection.prepareStatement("DELETE FROM voice_call WHERE id IN ($ph)").use { s ->
                    oldCallIds.forEachIndexed { i, id -> s.setInt(i + 1, id) }
                    callsDeleted = s.executeUpdate()
                }
            }

            if (smsDeleted + callsDeleted > 0) {
            }
            total += smsDeleted + callsDeleted
        }
        return total
    }

    /**
     * Records that a customer was active, keyed by phone number.
     *
     * Matching is by phone, not customer id, because `sms_message.customer_id` stays NULL until a
     * booking is confirmed — most inbound traffic only ever carries `counterparty_phone`.
     *
     * Any activity also **clears a pending deletion flag**: a customer who gets back in touch is
     * active by definition, so the two-year clock restarts and the grace window is cancelled. This
     * is the self-healing property that makes a wrong flag harmless as long as the customer calls.
     *
     * Monotonic — never moves [atMs] backwards, so an out-of-order or replayed write cannot make a
     * customer look staler than they are.
     */
    fun touchCustomerActivityByPhone(phone: String, atMs: Long = System.currentTimeMillis()) {
        val p = phone.trim()
        if (p.isBlank()) return
        val sql = """
            UPDATE customers
               SET last_activity_at = ?, deletion_flagged_at = NULL
             WHERE phone = ?
               AND (last_activity_at IS NULL OR last_activity_at < ?)
        """.trimIndent()
        runCatching {
            connection.prepareStatement(sql).use { stmt ->
                stmt.setLong(1, atMs)
                stmt.setString(2, p)
                stmt.setLong(3, atMs)
                stmt.executeUpdate()
            }
        }
    }

    /** As [touchCustomerActivityByPhone] but by customer id — used where the id is known (bookings). */
    fun touchCustomerActivity(customerId: Int, atMs: Long = System.currentTimeMillis()) {
        val sql = """
            UPDATE customers
               SET last_activity_at = ?, deletion_flagged_at = NULL
             WHERE id = ?
               AND (last_activity_at IS NULL OR last_activity_at < ?)
        """.trimIndent()
        runCatching {
            connection.prepareStatement(sql).use { stmt ->
                stmt.setLong(1, atMs)
                stmt.setInt(2, customerId)
                stmt.setLong(3, atMs)
                stmt.executeUpdate()
            }
        }
    }

    /**
     * One-time backfill of [last_activity_at] from whatever evidence still exists.
     *
     * Communication retention only ever deletes rows **older** than its window, so for a customer
     * with any surviving SMS/call/appointment, the newest surviving row *is* their most recent
     * activity — this is an exact reconstruction, not a guess.
     *
     * Known bound: shops may have different `communication_retention_days`, so a customer whose
     * most recent contact was with a short-retention shop and whose only surviving row is older
     * (from a long-retention shop) is backfilled too early, making them look staler than they are.
     * Today both test shops (the only ones at 5 days) have zero SMS and zero calls, so this cannot
     * bite; the 30-day grace window and the WebAdmin review list are the backstop if it ever does.
     *
     * Customers with **no** surviving evidence are left NULL — unknown, which never authorises
     * deletion. Idempotent: only fills NULLs, so it is safe to run on every boot.
     *
     * @return the total number of customers that now have a stamp (not just the newly filled).
     */
    fun backfillCustomerActivity(): Int {
        val sql = """
            UPDATE customers
               SET last_activity_at = (
                   SELECT MAX(t) FROM (
                       SELECT MAX(s.created_at) AS t FROM sms_message s
                        WHERE s.customer_id = customers.id OR s.counterparty_phone = customers.phone
                       UNION ALL
                       SELECT MAX(v.started_at) AS t FROM voice_call v
                        WHERE v.customer_id = customers.id OR v.from_phone = customers.phone
                       UNION ALL
                       SELECT MAX(a.date_time) AS t FROM appointments a
                        WHERE a.customer_id = customers.id
                   )
               )
             WHERE last_activity_at IS NULL
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.executeUpdate()
        }
        // The subquery yields NULL where no evidence survives, so those rows stay unknown.
        // Count only the ones that actually got a value.
        connection.prepareStatement(
            "SELECT COUNT(*) FROM customers WHERE last_activity_at IS NOT NULL"
        ).use { stmt ->
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt(1) else 0
        }
    }

    /**
     * The eligibility predicate for deletion, shared by flagging, unflagging and deleting so the
     * three can never disagree. Bound parameters, in order: cutoff, now, cutoff, cutoff.
     *
     * Everything here is a positive assertion of inactivity. Note `last_activity_at IS NOT NULL`:
     * an unknown last-activity is a third state and must not be read as "inactive".
     * A starred customer (a manager's follow-up flag) is never eligible, and because the predicate
     * is shared, starring one also withdraws an existing deletion flag in stage 0.
     */
    private val customerInactivePredicate = """
            c.last_activity_at IS NOT NULL
        AND c.last_activity_at < ?
        AND NOT EXISTS (
            SELECT 1 FROM appointments a WHERE a.customer_id = c.id AND a.date_time > ?
        )
        AND NOT EXISTS (
            SELECT 1 FROM sms_message s
             WHERE (s.customer_id = c.id OR s.counterparty_phone = c.phone) AND s.created_at > ?
        )
        AND NOT EXISTS (
            SELECT 1 FROM voice_call v
             WHERE (v.customer_id = c.id OR v.from_phone = c.phone) AND v.started_at > ?
        )
        AND NOT EXISTS (
            SELECT 1 FROM phone_blacklist b WHERE b.phone_e164 = c.phone AND b.active = 1
        )
        AND c.starred_at IS NULL
    """.trimIndent()

    data class CustomerRetentionSummary(
        val flagged: Int = 0,
        val unflagged: Int = 0,
        val deleted: Int = 0,
        /** Customers past the window whose last activity is unknown, so deliberately left alone. */
        val skippedUnknown: Int = 0,
        val inactivityDays: Int = 0,
        val graceDays: Int = 0,
    )

    /**
     * Two-stage customer retention: flag long-inactive profiles, then delete them after a grace
     * period during which they are visible in WebAdmin and can be kept.
     *
     * ```
     * TRIGGER:  customers.last_activity_at older than max(customer_retention_days) across shops
     *           (default 730 days), evaluated hourly by the cleanup scheduler.
     * EVIDENCE: STRONG. last_activity_at is written at the moment of each call/SMS/booking and is
     *           never inferred from rows that another retention job may already have deleted.
     *           A NULL stamp is "unknown", excluded by the predicate, and never deleted.
     * BLAST:    one customer profile row per firing (plus deactivating their blacklist entries via
     *           deleteCustomer). Communications are not touched. No effect on calls, trunks or
     *           config; nothing here can interrupt a call in progress.
     * GUARD:    four independent protections, re-evaluated every sweep and required again before
     *           the DELETE (not merely at flag time): a future appointment, any SMS or call inside
     *           the window, an active blacklist entry, and an unknown activity stamp. Plus the
     *           30-day grace, which any activity cancels outright by clearing the flag.
     *           A live call needs no separate guard: an in-progress call or SMS has a row dated
     *           now, which is inside the window, so that customer is never eligible.
     * IF WRONG: a customer profile (name, phone, language, CallApp name) is lost. Their booking
     *           history and message history survive. The next time they call or text they are
     *           re-created as a new "New/NoName" customer, so the shop can still serve them — the
     *           loss is their recognised name, not their ability to get through.
     * ```
     *
     * The window is the **most lenient** across shops, so one shop with a short setting can never
     * delete a customer another shop still considers active.
     */
    fun runCustomerRetention(
        graceDays: Int = CUSTOMER_DELETION_GRACE_DAYS,
        /** Injectable clock. Tests advance it instead of back-dating rows behind the API. */
        now: Long = System.currentTimeMillis(),
    ): CustomerRetentionSummary {
        val shops = getAllShops()
        if (shops.isEmpty()) return CustomerRetentionSummary()

        val inactivityDays = shops
            .mapNotNull { runCatching { getShopVoiceConfig(it.id).customerRetentionDays }.getOrNull() }
            .maxOrNull()
            ?: return CustomerRetentionSummary()   // could not read any config → do nothing

        val cutoff = now - inactivityDays * 24L * 60 * 60 * 1000
        val graceMs = graceDays * 24L * 60 * 60 * 1000

        // ── Evaluate eligibility ONCE, for all three stages ──────────────────
        // One evaluation per sweep, not three: measured at 5.6s of full table scans on the live
        // DB before the supporting indexes existed, and this runs on the single serialized SQLite
        // connection that also handles inbound SMS and call logging. Evaluating once also means
        // the three stages act on one consistent snapshot and cannot disagree with each other.
        //
        // The flag is still re-verified against this fresh snapshot before any DELETE — a flag can
        // be up to 30 days old, and that is the gap that matters, not the microseconds within a
        // sweep.
        val eligible = mutableSetOf<Int>()
        connection.prepareStatement(
            "SELECT c.id FROM customers c WHERE $customerInactivePredicate"
        ).use { stmt ->
            stmt.setLong(1, cutoff)   // last_activity_at <
            stmt.setLong(2, now)      // no future appointment
            stmt.setLong(3, cutoff)   // no SMS inside window
            stmt.setLong(4, cutoff)   // no call inside window
            val rs = stmt.executeQuery()
            while (rs.next()) eligible += rs.getInt("id")
        }

        // ── Stage 0: un-flag anyone who no longer qualifies ──────────────────
        // A flag is a statement about the present, so it has to be withdrawn when it stops being
        // true — otherwise a customer who became active during the grace window would still be
        // deleted. touchCustomerActivity* already clears the flag on contact; this covers the
        // other routes back to active (a booking made on their behalf, a blacklist entry added,
        // an admin raising the retention window).
        var unflagged = 0
        connection.prepareStatement(
            "SELECT id FROM customers WHERE deletion_flagged_at IS NOT NULL"
        ).use { stmt ->
            val rs = stmt.executeQuery()
            val toClear = mutableListOf<Int>()
            while (rs.next()) {
                val id = rs.getInt("id")
                if (id !in eligible) toClear += id
            }
            for (id in toClear) {
                connection.prepareStatement(
                    "UPDATE customers SET deletion_flagged_at = NULL WHERE id = ?"
                ).use { u -> u.setInt(1, id); unflagged += u.executeUpdate() }
            }
        }

        // ── Stage 1: flag newly-inactive customers ───────────────────────────
        var flagged = 0
        for (id in eligible) {
            connection.prepareStatement(
                "UPDATE customers SET deletion_flagged_at = ? WHERE id = ? AND deletion_flagged_at IS NULL"
            ).use { stmt ->
                stmt.setLong(1, now)
                stmt.setInt(2, id)
                flagged += stmt.executeUpdate()
            }
        }

        // ── Stage 2: delete those whose grace has elapsed ────────────────────
        // Only ids in `eligible`, so a customer who became active since being flagged is excluded
        // even though their flag is still set (stage 0 clears it in the same sweep).
        val dueIds = mutableListOf<Int>()
        connection.prepareStatement(
            """
            SELECT id FROM customers
             WHERE deletion_flagged_at IS NOT NULL AND deletion_flagged_at <= ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setLong(1, now - graceMs)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                val id = rs.getInt("id")
                if (id in eligible) dueIds += id
            }
        }

        var deleted = 0
        for (id in dueIds) {
            // Read the evidence BEFORE destroying the row — reading it afterwards always returned
            // "unknown", which would have made the audit line useless exactly when it is needed.
            val phone = getCustomerById(id)?.phone
            val last = getCustomerLastActivity(id)
            if (deleteCustomer(id)) {
                deleted++
                // §7: every destructive action announces itself, with the evidence it acted on.
                // No callLive field: a call or SMS in progress writes a voice_call/sms_message row
                // dated now, which is inside the window, so an active customer cannot be eligible.
                println("[Retention] DELETED customer id=$id phone=${maskPhone(phone)} " +
                        "evidence=lastActivity=${last?.let { java.time.Instant.ofEpochMilli(it) } ?: "unknown"} " +
                        "inactiveDays=$inactivityDays graceDays=$graceDays")
            }
        }

        // Visibility for the deliberate non-action: customers old enough to qualify but with no
        // activity stamp at all. A guard that suppresses silently is indistinguishable from one
        // that never fires.
        val skippedUnknown = connection.prepareStatement(
            "SELECT COUNT(*) FROM customers WHERE last_activity_at IS NULL"
        ).use { stmt ->
            val rs = stmt.executeQuery()
            if (rs.next()) rs.getInt(1) else 0
        }

        return CustomerRetentionSummary(
            flagged = flagged,
            unflagged = unflagged,
            deleted = deleted,
            skippedUnknown = skippedUnknown,
            inactivityDays = inactivityDays,
            graceDays = graceDays,
        )
    }

    /**
     * One-time raise of every shop's customer window up to [targetDays] (two years).
     *
     * Existing shops carry an explicit `customer_retention_days` (365 for the live shops, 90 for
     * the test ones), so changing the Kotlin/DDL default alone would not reach any of them.
     *
     * Only ever raises, never lowers: a longer window keeps data for longer and deletes strictly
     * less, so this cannot destroy anything. A shop already above [targetDays] is left alone.
     *
     * Guarded by an `app_setting` marker so it runs exactly once — if the retention period is
     * later lowered deliberately from the web admin, this must not keep overriding that choice.
     *
     * @return the number of shops raised, or -1 if the migration had already run.
     */
    fun raiseCustomerRetentionToTwoYearsOnce(targetDays: Int = 730): Int {
        val marker = "migration_customer_retention_730"
        if (getSetting(marker) != null) return -1

        var raised = 0
        for (shop in getAllShops()) {
            val cfg = runCatching { getShopVoiceConfig(shop.id) }.getOrNull() ?: continue
            if (cfg.customerRetentionDays < targetDays) {
                upsertShopVoiceConfig(cfg.copy(customerRetentionDays = targetDays))
                raised++
            }
        }
        setSetting(marker, System.currentTimeMillis().toString())
        return raised
    }

    /** Raw `last_activity_at` for one customer, or null if never recorded. */
    fun getCustomerLastActivity(customerId: Int): Long? =
        connection.prepareStatement("SELECT last_activity_at FROM customers WHERE id = ?").use { stmt ->
            stmt.setInt(1, customerId)
            val rs = stmt.executeQuery()
            if (rs.next()) rs.getLong(1).takeIf { !rs.wasNull() } else null
        }

    /** Customers currently flagged for deletion, newest flag first, for the WebAdmin review list. */
    fun getCustomersFlaggedForDeletion(): List<FlaggedCustomer> {
        val sql = """
            SELECT id, phone, name, last_activity_at, deletion_flagged_at
              FROM customers
             WHERE deletion_flagged_at IS NOT NULL
             ORDER BY deletion_flagged_at ASC, id ASC
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            val rs = stmt.executeQuery()
            val out = mutableListOf<FlaggedCustomer>()
            while (rs.next()) {
                out += FlaggedCustomer(
                    id = rs.getInt("id"),
                    phone = rs.getString("phone") ?: "",
                    name = rs.getString("name") ?: "",
                    lastActivityAt = rs.getLong("last_activity_at").takeIf { !rs.wasNull() },
                    flaggedAt = rs.getLong("deletion_flagged_at"),
                )
            }
            return out
        }
    }

    /**
     * Admin "Keep this customer": clears the deletion flag and restarts the inactivity clock by
     * stamping activity now, so the customer is not immediately re-flagged on the next sweep.
     */
    fun keepCustomer(customerId: Int): Boolean {
        val sql = """
            UPDATE customers
               SET deletion_flagged_at = NULL, last_activity_at = ?
             WHERE id = ?
        """.trimIndent()
        connection.prepareStatement(sql).use { stmt ->
            stmt.setLong(1, System.currentTimeMillis())
            stmt.setInt(2, customerId)
            return stmt.executeUpdate() > 0
        }
    }

    // =========================================================================
    // Financial reporting
    // =========================================================================

    /**
     * Build a [FinancialReport] for [shopId] covering [fromMs]..[toMs] (epoch-ms, inclusive).
     *
     * Each appointment row is placed into a bucket determined by [bucketFn], which returns
     * a canonical bucket key (e.g. "2026-05-05" for daily or "2026-05" for monthly bucketing).
     *
     * @param bucketLabels   Ordered list of (bucketKey, humanLabel) for every bucket in the period,
     *                       including those with no activity (so rows with zeros appear).
     * @param bucketFn       Maps an epoch-ms appointment datetime → bucket key.
     */
    fun buildFinancialReport(
        shopId: Int,
        fromMs: Long,
        toMs: Long,
        bucketLabels: List<Pair<String, String>>,
        bucketFn: (Long) -> String,
    ): FinancialReport {
        val shop = getShopById(shopId) ?: throw IllegalArgumentException("Shop $shopId not found")

        // Raw query: employee_id + date_time + price for all appointments in the window
        val sql = """
            SELECT employee_id, date_time, price
            FROM appointments
            WHERE shop_id = ? AND date_time >= ? AND date_time <= ?
            ORDER BY date_time ASC
        """.trimIndent()

        // bucket key → (employeeId → sumPrice)
        val bucketEmpMap = mutableMapOf<String, MutableMap<Int, Double>>()
        val employeeIdsSeen = mutableSetOf<Int>()

        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setLong(2, fromMs)
            stmt.setLong(3, toMs)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                val empId = rs.getInt("employee_id")
                val dt    = rs.getLong("date_time")
                val price = rs.getDouble("price")
                val key   = bucketFn(dt)
                employeeIdsSeen += empId
                bucketEmpMap.getOrPut(key) { mutableMapOf() }
                    .merge(empId, price, Double::plus)
            }
        }

        // Resolve employees: all employees for this shop that appeared in the report,
        // ordered by name for a consistent column layout.
        val allShopEmployees = getEmployeesForShop(shopId).associateBy { it.id }
        val employees = employeeIdsSeen
            .mapNotNull { allShopEmployees[it] ?: getEmployeeById(it) }
            .sortedBy { it.name }

        // Build rows in bucket order
        val rows = bucketLabels.map { (key, label) ->
            val empMap = bucketEmpMap[key] ?: emptyMap()
            val earnings = employees.associate { emp ->
                emp.id to (empMap[emp.id] ?: 0.0)
            }
            val total = earnings.values.sum()
            FinancialReportRow(label = label, earnings = earnings, total = total)
        }

        val employeeTotals = employees.associate { emp ->
            emp.id to rows.sumOf { it.earnings[emp.id] ?: 0.0 }
        }
        val grandTotal = employeeTotals.values.sum()

        return FinancialReport(
            shop = shop,
            employees = employees,
            rows = rows,
            employeeTotals = employeeTotals,
            grandTotal = grandTotal,
        )
    }

    // =========================================================================
    // Group chat
    // =========================================================================

    fun insertGroupChatMessage(
        shopId: Int,
        senderType: String,
        senderId: Int,
        senderName: String,
        body: String,
    ): GroupChatMessage {
        val now = System.currentTimeMillis()
        // manager_id is a legacy NOT NULL column, no longer the room key — write 0. Room key = shop_id.
        connection.prepareStatement(
            "INSERT INTO group_chat_message (manager_id, shop_id, sender_type, sender_id, sender_name, body, created_at) VALUES (0, ?, ?, ?, ?, ?, ?)"
        ).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setString(2, senderType)
            stmt.setInt(3, senderId)
            stmt.setString(4, senderName)
            stmt.setString(5, body)
            stmt.setLong(6, now)
            stmt.executeUpdate()
        }
        // SQLite JDBC doesn't implement getGeneratedKeys() — use last_insert_rowid() instead.
        val newId = connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            if (rs.next()) rs.getInt(1) else -1
        }
        return GroupChatMessage(id = newId, shopId = shopId, senderType = senderType,
            senderId = senderId, senderName = senderName, body = body, createdAt = now)
    }

    /** Returns up to [limit] messages for a shop's room (shop + pool managers), oldest first. */
    fun getGroupChatMessages(shopId: Int, limit: Int = 200): List<GroupChatMessage> {
        val result = mutableListOf<GroupChatMessage>()
        connection.prepareStatement(
            "SELECT id, shop_id, sender_type, sender_id, sender_name, body, created_at FROM group_chat_message WHERE shop_id = ? ORDER BY created_at DESC LIMIT ?"
        ).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setInt(2, limit)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                result += GroupChatMessage(
                    id = rs.getInt("id"), shopId = rs.getInt("shop_id"),
                    senderType = rs.getString("sender_type"), senderId = rs.getInt("sender_id"),
                    senderName = rs.getString("sender_name"), body = rs.getString("body"),
                    createdAt = rs.getLong("created_at"),
                )
            }
        }
        return result.reversed() // oldest first for chat display
    }

    /** Resolves the manager_id that owns a given shop. */
    fun getManagerIdForShop(shopId: Int): Int? {
        connection.prepareStatement("SELECT manager_id FROM shops WHERE id = ?").use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt("manager_id").takeIf { !rs.wasNull() && it > 0 } else null
        }
    }

    // =========================================================================
    // Multi-tenant owner helpers
    // =========================================================================

    /**
     * Ensures a default owner (id=1, slug="default") exists and then backfills
     * owner_id = 1 on all existing rows that still have owner_id IS NULL.
     * Safe to call on every startup — all operations are idempotent.
     */
    private fun ensureDefaultOwnerAndBackfill() {
        val now = System.currentTimeMillis()
        connection.createStatement().use { stmt ->
            val rs = stmt.executeQuery("SELECT COUNT(*) FROM owners")
            val count = if (rs.next()) rs.getInt(1) else 0
            if (count == 0) {
                connection.prepareStatement(
                    "INSERT INTO owners (name, slug, active, created_at) VALUES ('Default Owner', 'default', 1, ?)"
                ).use { ins -> ins.setLong(1, now); ins.executeUpdate() }
            }
        }
        listOf(
            "UPDATE shops     SET owner_id = 1 WHERE owner_id IS NULL",
            "UPDATE managers  SET owner_id = 1 WHERE owner_id IS NULL",
            "UPDATE employees SET owner_id = 1 WHERE owner_id IS NULL",
            "UPDATE services  SET owner_id = 1 WHERE owner_id IS NULL",
            // Customers get the owner of a shop they had contact with; only when the system has
            // exactly one owner is the remainder given to that owner.
            """UPDATE customers SET owner_id = (
                   SELECT s.owner_id FROM shops s
                   WHERE s.owner_id IS NOT NULL AND s.id IN (
                       SELECT m.shop_id FROM sms_message m WHERE m.customer_id = customers.id
                       UNION SELECT v.shop_id FROM voice_call v WHERE v.customer_id = customers.id
                   ) ORDER BY s.id LIMIT 1
               ) WHERE owner_id IS NULL""",
            "UPDATE customers SET owner_id = (SELECT id FROM owners LIMIT 1) WHERE owner_id IS NULL AND (SELECT COUNT(*) FROM owners) = 1",
            "UPDATE app_account SET owner_id = 1 WHERE owner_id IS NULL",
            // phone_blacklist was missing from this list. Harmless so far (no NULL rows exist in
            // production), but a NULL here used to mean a block that enforcement still applied
            // while the app could neither show nor remove it. The read path no longer depends on
            // this column, so this is belt-and-braces: keep it truthful as provenance.
            "UPDATE phone_blacklist SET owner_id = (SELECT s.owner_id FROM shops s WHERE s.id = phone_blacklist.shop_id) WHERE owner_id IS NULL",
        ).forEach { sql ->
            try {
                val updated = connection.createStatement().use { it.executeUpdate(sql) }
                if (updated > 0) println("[Owner] Backfilled $updated rows: $sql")
            } catch (_: Exception) {}
        }
    }

    /**
     * Seeds shop_manager from the legacy 1:1 shops.manager_id so the covering set
     * equals today's behaviour on first run. Idempotent (INSERT OR IGNORE), and only
     * ever adds a shop's own primary manager — it never removes owner-curated pool rows.
     */
    private fun ensureManagerPoolBackfill() {
        try {
            val inserted = connection.createStatement().use {
                it.executeUpdate("""
                    INSERT OR IGNORE INTO shop_manager (shop_id, manager_id, owner_id, created_at)
                    SELECT id, manager_id, owner_id, ${System.currentTimeMillis()}
                    FROM shops
                    WHERE manager_id IS NOT NULL AND manager_id > 0
                """.trimIndent())
            }
            if (inserted > 0) println("[ManagerPool] Backfilled $inserted shop_manager row(s) from shops.manager_id")
        } catch (e: Exception) {
            println("[ManagerPool] Backfill skipped: ${e.message}")
        }
    }

    fun getAllOwners(): List<Owner> {
        connection.prepareStatement("SELECT id, name, slug, active, created_at FROM owners ORDER BY name").use { stmt ->
            val rs = stmt.executeQuery()
            return buildList {
                while (rs.next()) {
                    add(Owner(
                        id        = rs.getInt("id"),
                        name      = rs.getString("name"),
                        slug      = rs.getString("slug"),
                        active    = rs.getInt("active") != 0,
                        createdAt = rs.getLong("created_at"),
                    ))
                }
            }
        }
    }

    fun getOwnerById(id: Int): Owner? {
        connection.prepareStatement("SELECT id, name, slug, active, created_at FROM owners WHERE id = ?").use { stmt ->
            stmt.setInt(1, id)
            val rs = stmt.executeQuery()
            if (!rs.next()) return null
            return Owner(
                id        = rs.getInt("id"),
                name      = rs.getString("name"),
                slug      = rs.getString("slug"),
                active    = rs.getInt("active") != 0,
                createdAt = rs.getLong("created_at"),
            )
        }
    }

    fun addOwner(name: String, slug: String?): Int {
        val now = System.currentTimeMillis()
        connection.prepareStatement(
            "INSERT INTO owners (name, slug, active, created_at) VALUES (?, ?, 1, ?)"
        ).use { stmt ->
            stmt.setString(1, name.trim())
            stmt.setString(2, slug?.trim()?.takeIf { it.isNotBlank() })
            stmt.setLong(3, now)
            stmt.executeUpdate()
        }
        return connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            if (rs.next()) rs.getInt(1) else -1
        }
    }

    fun updateOwner(id: Int, name: String, slug: String?, active: Boolean) {
        connection.prepareStatement(
            "UPDATE owners SET name = ?, slug = ?, active = ? WHERE id = ?"
        ).use { stmt ->
            stmt.setString(1, name.trim())
            stmt.setString(2, slug?.trim()?.takeIf { it.isNotBlank() })
            stmt.setInt(3, if (active) 1 else 0)
            stmt.setInt(4, id)
            stmt.executeUpdate()
        }
    }

    fun getOwnerIdForShop(shopId: Int): Int? {
        connection.prepareStatement("SELECT owner_id FROM shops WHERE id = ?").use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt("owner_id").takeIf { !rs.wasNull() && it > 0 } else null
        }
    }

    /** The tenant a customer belongs to, so side effects of editing them stay inside it. */
    fun getOwnerIdForCustomer(customerId: Int): Int? {
        connection.prepareStatement("SELECT owner_id FROM customers WHERE id = ?").use { stmt ->
            stmt.setInt(1, customerId)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt("owner_id").takeIf { !rs.wasNull() && it > 0 } else null
        }
    }

    // ── Therapists (employees seen from the manager app) ──────────────────────

    private fun readTherapist(rs: java.sql.ResultSet): TherapistDto {
        val count = rs.getInt("shop_employee_count")
        return TherapistDto(
            id = rs.getInt("id"),
            name = rs.getString("name"),
            mobile = rs.getString("phone")?.trim()?.takeIf { it.isNotBlank() },
            shopId = rs.getInt("shop_id"),
            shopName = rs.getString("shop_name"),
            lineNumber = rs.getString("phone_number")?.trim()?.takeIf { it.isNotBlank() },
            numberMode = if (count == 1) "dedicated" else "shared",
        )
    }

    private val therapistSelect = """
        SELECT e.id, e.name, e.phone, s.id AS shop_id, s.name AS shop_name, t.phone_number,
               (SELECT COUNT(*) FROM employee_shop x WHERE x.shop_id = s.id) AS shop_employee_count
        FROM employees e
        JOIN employee_shop es ON es.employee_id = e.id
        JOIN shops s ON s.id = es.shop_id
        LEFT JOIN shop_telephony_config t ON t.shop_id = s.id
    """.trimIndent()

    /** The therapists of one owner, one entry per employee (the lowest shop id when several). */
    fun getTherapistsForOwner(ownerId: Int): List<TherapistDto> {
        connection.prepareStatement("$therapistSelect WHERE s.owner_id = ? ORDER BY s.id, e.id").use { stmt ->
            stmt.setInt(1, ownerId)
            val rs = stmt.executeQuery()
            val seen = HashSet<Int>()
            val out = mutableListOf<TherapistDto>()
            while (rs.next()) {
                val t = readTherapist(rs)
                if (seen.add(t.id)) out.add(t)
            }
            return out
        }
    }

    fun getTherapistForOwner(id: Int, ownerId: Int): TherapistDto? =
        getTherapistsForOwner(ownerId).firstOrNull { it.id == id }

    /**
     * One month of accounts for a therapist: every date of the month with the sum of its job
     * lines, and the month totals. Amounts are øre. A total is cash minus MobilePay1, MobilePay2, Revolut and food.
     */
    fun getAccountsMonth(employeeId: Int, month: java.time.YearMonth): AccountsMonthDto {
        val entered = HashMap<String, AccountDayDto>()
        connection.prepareStatement(
            """
            SELECT day, SUM(cash) AS cash, SUM(mobilepay) AS mobilepay, SUM(mobilepay2) AS mobilepay2,
                   SUM(revolut) AS revolut, SUM(food) AS food
            FROM account_jobs WHERE employee_id = ? AND day >= ? AND day <= ? GROUP BY day
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, employeeId)
            stmt.setString(2, month.atDay(1).toString())
            stmt.setString(3, month.atEndOfMonth().toString())
            val rs = stmt.executeQuery()
            while (rs.next()) {
                val day = rs.getString("day")
                entered[day] = accountDay(day, rs.getLong("cash"), rs.getLong("mobilepay"), rs.getLong("mobilepay2"), rs.getLong("revolut"), rs.getLong("food"))
            }
        }
        val settled = settledDays(employeeId, month.atDay(1).toString(), month.atEndOfMonth().toString())
        val days = (1..month.lengthOfMonth()).map { d ->
            val key = month.atDay(d).toString()
            (entered[key] ?: accountDay(key, 0, 0, 0, 0, 0)).copy(settled = key in settled)
        }
        fun sums(label: String, list: List<AccountDayDto>) = accountDay(
            label,
            list.sumOf { it.cash }, list.sumOf { it.mobilepay }, list.sumOf { it.mobilepay2 },
            list.sumOf { it.revolut }, list.sumOf { it.food },
        )
        return AccountsMonthDto(month.toString(), days, sums(month.toString(), days), sums(month.toString(), days.filter { !it.settled }))
    }

    /** The dates from `first` to `last` (yyyy-MM-dd, both included) that are marked settled for the therapist. */
    private fun settledDays(employeeId: Int, first: String, last: String): Set<String> {
        val result = HashSet<String>()
        connection.prepareStatement("SELECT day FROM account_settled WHERE employee_id = ? AND day >= ? AND day <= ?").use { stmt ->
            stmt.setInt(1, employeeId)
            stmt.setString(2, first)
            stmt.setString(3, last)
            val rs = stmt.executeQuery()
            while (rs.next()) result += rs.getString("day")
        }
        return result
    }

    /**
     * Marks the days as settled, or removes the mark. Throws IllegalArgumentException (shown to the app) for no
     * days, more than ACCOUNT_SETTLE_MAX_DAYS days, or a text that is not a date.
     */
    fun setAccountsSettled(employeeId: Int, days: List<String>, settled: Boolean) {
        if (days.isEmpty()) throw IllegalArgumentException("No days given")
        if (days.size > ACCOUNT_SETTLE_MAX_DAYS) throw IllegalArgumentException("At most $ACCOUNT_SETTLE_MAX_DAYS days at a time")
        val dates = days.map { text ->
            runCatching { java.time.LocalDate.parse(text) }.getOrNull()?.toString()
                ?: throw IllegalArgumentException("$text is not a date (yyyy-MM-dd)")
        }.distinct()
        val now = System.currentTimeMillis()
        inTransaction {
            for (day in dates) {
                val sql = if (settled) "INSERT OR REPLACE INTO account_settled (employee_id, day, settled_at) VALUES (?, ?, ?)"
                else "DELETE FROM account_settled WHERE employee_id = ? AND day = ?"
                connection.prepareStatement(sql).use { stmt ->
                    stmt.setInt(1, employeeId)
                    stmt.setString(2, day)
                    if (settled) stmt.setLong(3, now)
                    stmt.executeUpdate()
                }
            }
        }
    }

    private fun accountDay(day: String, cash: Long, mobilepay: Long, mobilepay2: Long, revolut: Long, food: Long) =
        AccountDayDto(day, cash, mobilepay, revolut, food, cash - mobilepay - mobilepay2 - revolut - food, mobilepay2)

    /** The stored job lines of one day, in line order, with the day totals. Empty lines are not stored. */
    fun getAccountsDay(employeeId: Int, date: java.time.LocalDate): AccountDayJobsDto {
        val jobs = ArrayList<AccountJobDto>()
        connection.prepareStatement(
            "SELECT line, cash, mobilepay, mobilepay2, revolut, food FROM account_jobs WHERE employee_id = ? AND day = ? ORDER BY line"
        ).use { stmt ->
            stmt.setInt(1, employeeId)
            stmt.setString(2, date.toString())
            val rs = stmt.executeQuery()
            while (rs.next()) {
                val cash = rs.getLong("cash"); val mobilepay = rs.getLong("mobilepay"); val mobilepay2 = rs.getLong("mobilepay2")
                val revolut = rs.getLong("revolut"); val food = rs.getLong("food")
                jobs += AccountJobDto(
                    line = rs.getInt("line"), cash = cash, mobilepay = mobilepay, revolut = revolut, food = food,
                    total = cash - mobilepay - mobilepay2 - revolut - food, mobilepay2 = mobilepay2,
                )
            }
        }
        val settled = date.toString() in settledDays(employeeId, date.toString(), date.toString())
        return AccountDayJobsDto(
            date.toString(), jobs,
            accountDay(
                date.toString(), jobs.sumOf { it.cash }, jobs.sumOf { it.mobilepay }, jobs.sumOf { it.mobilepay2 ?: 0L },
                jobs.sumOf { it.revolut }, jobs.sumOf { it.food },
            ).copy(settled = settled),
            settled,
        )
    }

    /**
     * Replaces all job lines of one day in one transaction. A line with every amount zero is not
     * stored. Throws IllegalArgumentException (shown to the app) for a line number outside
     * 1..ACCOUNT_JOB_MAX_LINES, a repeated line, or an amount that is negative or above the limit.
     * A line without a mobilepay2 value (a request from an app version with no MobilePay2 column) keeps
     * the stored MobilePay2 of the same line. A change of any amount removes the settled mark of the day;
     * a save that leaves every amount as stored keeps it.
     */
    fun saveAccountsDay(employeeId: Int, date: java.time.LocalDate, jobs: List<AccountJobDto>): AccountDayJobsDto {
        val seen = HashSet<Int>()
        for (j in jobs) {
            if (j.line < 1 || j.line > ACCOUNT_JOB_MAX_LINES) throw IllegalArgumentException("Job line must be 1 to $ACCOUNT_JOB_MAX_LINES")
            if (!seen.add(j.line)) throw IllegalArgumentException("Job line ${j.line} is given twice")
            for (amount in listOf(j.cash, j.mobilepay, j.mobilepay2 ?: 0L, j.revolut, j.food)) {
                if (amount < 0) throw IllegalArgumentException("Amounts cannot be negative")
                if (amount > ACCOUNT_AMOUNT_MAX_ORE) throw IllegalArgumentException("An amount is above the limit of ${ACCOUNT_AMOUNT_MAX_ORE / 100} kr")
            }
        }
        val now = System.currentTimeMillis()
        inTransaction {
            val storedMobilepay2 = HashMap<Int, Long>()
            val storedAmounts = HashMap<Int, List<Long>>()
            connection.prepareStatement("SELECT line, cash, mobilepay, mobilepay2, revolut, food FROM account_jobs WHERE employee_id = ? AND day = ?").use { stmt ->
                stmt.setInt(1, employeeId)
                stmt.setString(2, date.toString())
                val rs = stmt.executeQuery()
                while (rs.next()) {
                    storedMobilepay2[rs.getInt("line")] = rs.getLong("mobilepay2")
                    storedAmounts[rs.getInt("line")] = listOf(rs.getLong("cash"), rs.getLong("mobilepay"), rs.getLong("mobilepay2"), rs.getLong("revolut"), rs.getLong("food"))
                }
            }
            val newAmounts = HashMap<Int, List<Long>>()
            connection.prepareStatement("DELETE FROM account_jobs WHERE employee_id = ? AND day = ?").use { stmt ->
                stmt.setInt(1, employeeId)
                stmt.setString(2, date.toString())
                stmt.executeUpdate()
            }
            for (j in jobs) {
                val mobilepay2 = j.mobilepay2 ?: storedMobilepay2[j.line] ?: 0L
                if (j.cash == 0L && j.mobilepay == 0L && mobilepay2 == 0L && j.revolut == 0L && j.food == 0L) continue
                newAmounts[j.line] = listOf(j.cash, j.mobilepay, mobilepay2, j.revolut, j.food)
                connection.prepareStatement(
                    "INSERT INTO account_jobs (employee_id, day, line, cash, mobilepay, mobilepay2, revolut, food, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
                ).use { stmt ->
                    stmt.setInt(1, employeeId)
                    stmt.setString(2, date.toString())
                    stmt.setInt(3, j.line)
                    stmt.setLong(4, j.cash)
                    stmt.setLong(5, j.mobilepay)
                    stmt.setLong(6, mobilepay2)
                    stmt.setLong(7, j.revolut)
                    stmt.setLong(8, j.food)
                    stmt.setLong(9, now)
                    stmt.executeUpdate()
                }
            }
            if (newAmounts != storedAmounts) {
                connection.prepareStatement("DELETE FROM account_settled WHERE employee_id = ? AND day = ?").use { stmt ->
                    stmt.setInt(1, employeeId)
                    stmt.setString(2, date.toString())
                    stmt.executeUpdate()
                }
            }
        }
        return getAccountsDay(employeeId, date)
    }

    /** The address of a shop, or an empty text when it has none. */
    fun getShopAddress(shopId: Int): String =
        connection.prepareStatement("SELECT address FROM shops WHERE id = ?").use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            if (rs.next()) rs.getString("address")?.trim().orEmpty() else ""
        }

    /** The price list text of every therapist in a shop, in name order. A therapist with none has an empty text. */
    fun getPriceListsForShop(shopId: Int): List<TherapistPriceListDto> =
        connection.prepareStatement(
            """
            SELECT e.id, e.name, e.price_list
            FROM employees e JOIN employee_shop es ON e.id = es.employee_id
            WHERE es.shop_id = ? ORDER BY e.name COLLATE NOCASE, e.id
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, shopId)
            val rs = stmt.executeQuery()
            val out = ArrayList<TherapistPriceListDto>()
            while (rs.next()) out += TherapistPriceListDto(rs.getInt("id"), rs.getString("name"), rs.getString("price_list") ?: "")
            out
        }

    /**
     * Saves a therapist's price list and returns the saved text. Line breaks are stored as \n and
     * leading and trailing white space is removed. A blank text clears the list. Throws
     * IllegalArgumentException (shown to the app) when the text is longer than PRICE_LIST_MAX_LENGTH.
     */
    fun setTherapistPriceList(employeeId: Int, text: String): String {
        val clean = text.replace("\r\n", "\n").replace('\r', '\n').trim()
        require(clean.length <= PRICE_LIST_MAX_LENGTH) { "The price list is longer than $PRICE_LIST_MAX_LENGTH characters" }
        connection.prepareStatement("UPDATE employees SET price_list = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, clean.ifEmpty { null })
            stmt.setInt(2, employeeId)
            stmt.executeUpdate()
        }
        return clean
    }

    /**
     * Renames a therapist. The shop name is not changed; calls and messages show the therapist's
     * name while the therapist is the only one in the shop. Returns null when the therapist is
     * not one of the owner's.
     */
    fun renameTherapist(id: Int, ownerId: Int, newName: String): UpdateTherapistResponse? {
        val name = newName.trim()
        require(name.isNotEmpty()) { "name is required" }
        require(name.length <= THERAPIST_NAME_MAX_LENGTH) { "name is longer than $THERAPIST_NAME_MAX_LENGTH characters" }
        val current = getTherapistForOwner(id, ownerId) ?: return null
        connection.prepareStatement("UPDATE employees SET name = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, name)
            stmt.setInt(2, id)
            stmt.executeUpdate()
        }
        return UpdateTherapistResponse(
            therapist = getTherapistForOwner(id, ownerId)!!,
            employeeRenamed = name != current.name,
        )
    }

    /**
     * Moves a therapist to another shop of the same owner. Returns null when the therapist or the
     * shop is not the owner's.
     */
    fun moveTherapist(id: Int, ownerId: Int, shopId: Int): TherapistDto? {
        getTherapistForOwner(id, ownerId) ?: return null
        if (!isShopOwnedBy(shopId, ownerId)) return null
        inTransaction { assignEmployeeToShop(id, shopId, exclusive = true) }
        return getTherapistForOwner(id, ownerId)
    }

    // ── Shops (as the manager app edits them) ─────────────────────────────────

    /** The owner's shops with their therapists and line numbers, ordered by id. */
    fun getShopDtosForOwner(ownerId: Int): List<ShopDto> {
        val therapistsByShop = HashMap<Int, MutableList<ShopTherapistDto>>()
        connection.prepareStatement(
            """
            SELECT es.shop_id, e.id, e.name
            FROM employee_shop es
            JOIN employees e ON e.id = es.employee_id
            JOIN shops s ON s.id = es.shop_id
            WHERE s.owner_id = ?
            ORDER BY e.id
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, ownerId)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                therapistsByShop.getOrPut(rs.getInt(1)) { mutableListOf() }
                    .add(ShopTherapistDto(rs.getInt(2), rs.getString(3)))
            }
        }
        connection.prepareStatement(
            """
            SELECT s.id, s.name, s.address, s.directions, t.phone_number
            FROM shops s
            LEFT JOIN shop_telephony_config t ON t.shop_id = s.id
            WHERE s.owner_id = ?
            ORDER BY s.id
            """.trimIndent()
        ).use { stmt ->
            stmt.setInt(1, ownerId)
            val rs = stmt.executeQuery()
            val out = mutableListOf<ShopDto>()
            while (rs.next()) {
                val id = rs.getInt("id")
                val therapists = therapistsByShop[id].orEmpty()
                val name = rs.getString("name")
                out.add(
                    ShopDto(
                        id = id,
                        name = name,
                        displayName = therapists.singleOrNull()?.name?.trim()?.takeIf { it.isNotEmpty() } ?: name,
                        address = rs.getString("address")?.takeIf { it.isNotBlank() },
                        directions = rs.getString("directions")?.takeIf { it.isNotBlank() },
                        lineNumber = rs.getString("phone_number")?.trim()?.takeIf { it.isNotBlank() },
                        therapists = therapists,
                    )
                )
            }
            return out
        }
    }

    fun getShopDtoForOwner(id: Int, ownerId: Int): ShopDto? =
        getShopDtosForOwner(ownerId).firstOrNull { it.id == id }

    /**
     * Changes the fields of a shop that are present in [req]. Returns null when the shop is not
     * the owner's. Throws [IllegalArgumentException] with a message for the app when a value is
     * not allowed: a blank or too long value.
     */
    fun updateShopForOwner(id: Int, ownerId: Int, req: UpdateShopRequest): ShopDto? {
        getShopDtoForOwner(id, ownerId) ?: return null
        var name: String? = null
        if (req.name != null) {
            name = req.name.trim()
            require(name.isNotEmpty()) { "name is required" }
            require(name.length <= SHOP_NAME_MAX_LENGTH) { "name is longer than $SHOP_NAME_MAX_LENGTH characters" }
        }
        val address = req.address?.trim()
        require(address == null || address.length <= SHOP_ADDRESS_MAX_LENGTH) {
            "address is longer than $SHOP_ADDRESS_MAX_LENGTH characters"
        }
        val directions = req.directions?.trim()
        require(directions == null || directions.length <= SHOP_DIRECTIONS_MAX_LENGTH) {
            "directions is longer than $SHOP_DIRECTIONS_MAX_LENGTH characters"
        }
        inTransaction {
            if (name != null) {
                connection.prepareStatement("UPDATE shops SET name = ? WHERE id = ?").use { stmt ->
                    stmt.setString(1, name)
                    stmt.setInt(2, id)
                    stmt.executeUpdate()
                }
            }
            if (address != null) {
                connection.prepareStatement("UPDATE shops SET address = ? WHERE id = ?").use { stmt ->
                    stmt.setString(1, address.ifBlank { null })
                    stmt.setInt(2, id)
                    stmt.executeUpdate()
                }
            }
            if (directions != null) {
                connection.prepareStatement("UPDATE shops SET directions = ? WHERE id = ?").use { stmt ->
                    stmt.setString(1, directions.ifBlank { null })
                    stmt.setInt(2, id)
                    stmt.executeUpdate()
                }
            }
        }
        return getShopDtoForOwner(id, ownerId)
    }

    // ── Quick messages (private to each manager) ──────────────────────────────

    fun getQuickMessages(managerId: Int): List<QuickMessageDto> {
        connection.prepareStatement(
            "SELECT id, text, sort_order FROM quick_message WHERE manager_id = ? ORDER BY sort_order, id"
        ).use { stmt ->
            stmt.setInt(1, managerId)
            val rs = stmt.executeQuery()
            val out = mutableListOf<QuickMessageDto>()
            while (rs.next()) out.add(QuickMessageDto(rs.getInt("id"), rs.getString("text"), rs.getInt("sort_order")))
            return out
        }
    }

    private fun checkQuickMessageText(text: String): String {
        val t = text.trim()
        require(t.isNotEmpty()) { "text is required" }
        require(t.codePointCount(0, t.length) <= QUICK_MESSAGE_MAX_LENGTH) {
            "text is longer than $QUICK_MESSAGE_MAX_LENGTH characters"
        }
        return t
    }

    /** Adds a message at the end of the manager's list. Fails when the list is full. */
    fun addQuickMessage(managerId: Int, ownerId: Int?, text: String): QuickMessageDto {
        val t = checkQuickMessageText(text)
        val existing = getQuickMessages(managerId)
        require(existing.size < QUICK_MESSAGE_MAX_COUNT) { "at most $QUICK_MESSAGE_MAX_COUNT quick messages" }
        val order = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1
        val now = System.currentTimeMillis()
        connection.prepareStatement(
            "INSERT INTO quick_message (manager_id, owner_id, text, sort_order, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)"
        ).use { stmt ->
            stmt.setInt(1, managerId)
            if (ownerId != null) stmt.setInt(2, ownerId) else stmt.setNull(2, java.sql.Types.INTEGER)
            stmt.setString(3, t)
            stmt.setInt(4, order)
            stmt.setLong(5, now)
            stmt.setLong(6, now)
            stmt.executeUpdate()
        }
        connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            rs.next()
            return QuickMessageDto(rs.getInt(1), t, order)
        }
    }

    /** Changes the text of one of the manager's own messages; false when it is not theirs. */
    fun updateQuickMessage(id: Int, managerId: Int, text: String): Boolean {
        val t = checkQuickMessageText(text)
        connection.prepareStatement(
            "UPDATE quick_message SET text = ?, updated_at = ? WHERE id = ? AND manager_id = ?"
        ).use { stmt ->
            stmt.setString(1, t)
            stmt.setLong(2, System.currentTimeMillis())
            stmt.setInt(3, id)
            stmt.setInt(4, managerId)
            return stmt.executeUpdate() > 0
        }
    }

    fun deleteQuickMessage(id: Int, managerId: Int): Boolean {
        connection.prepareStatement("DELETE FROM quick_message WHERE id = ? AND manager_id = ?").use { stmt ->
            stmt.setInt(1, id)
            stmt.setInt(2, managerId)
            return stmt.executeUpdate() > 0
        }
    }

    /** Sets the order. [ids] must be exactly the manager's current messages; otherwise nothing changes. */
    fun reorderQuickMessages(managerId: Int, ids: List<Int>): Boolean {
        val current = getQuickMessages(managerId).map { it.id }
        if (ids.size != current.size || ids.toSet() != current.toSet()) return false
        inTransaction {
            connection.prepareStatement("UPDATE quick_message SET sort_order = ? WHERE id = ? AND manager_id = ?").use { stmt ->
                ids.forEachIndexed { index, id ->
                    stmt.setInt(1, index)
                    stmt.setInt(2, id)
                    stmt.setInt(3, managerId)
                    stmt.executeUpdate()
                }
            }
        }
        return true
    }

    // ── Customer timeline ─────────────────────────────────────────────────────

    /**
     * Calls and SMS for one customer across all shops of the owner, newest first. [before] pages
     * to older entries; [shopId] limits the list to one shop. Returns null when the customer is
     * not the owner's, or [shopId] is not one of the owner's shops.
     */
    /** [allowedShopIds] limits the entries to those shops; null means every shop of the owner. */
    fun getCustomerTimeline(
        customerId: Int, ownerId: Int, shopId: Int?, before: Long?, limit: Int,
        allowedShopIds: Collection<Int>? = null,
    ): TimelineResponse? {
        if (getOwnerIdForCustomer(customerId) != ownerId) return null
        if (allowedShopIds != null && allowedShopIds.isEmpty()) return TimelineResponse(emptyList(), nextBefore = null)
        val allowedSql = allowedShopIds?.joinToString(",", prefix = "AND s.id IN (", postfix = ") ") { "?" } ?: ""
        if (shopId != null && !isShopOwnedBy(shopId, ownerId)) return null
        val phone = getCustomerById(customerId)?.phone ?: return null
        val capped = limit.coerceIn(1, 200)
        val entries = mutableListOf<TimelineEntry>()

        val smsSql = buildString {
            append("SELECT m.id, m.shop_id, ${shopDisplayNameSql("s").replace('\n', ' ')} AS shop_name, m.created_at, m.direction, m.body, m.status ")
            append("FROM sms_message m JOIN shops s ON s.id = m.shop_id ")
            append("WHERE s.owner_id = ? AND (m.customer_id = ? OR m.counterparty_phone = ?) ")
            append(allowedSql)
            if (shopId != null) append("AND m.shop_id = ? ")
            if (before != null) append("AND m.created_at < ? ")
            append("ORDER BY m.created_at DESC, m.id DESC LIMIT ?")
        }
        connection.prepareStatement(smsSql).use { stmt ->
            var i = 1
            stmt.setInt(i++, ownerId); stmt.setInt(i++, customerId); stmt.setString(i++, phone)
            allowedShopIds?.forEach { stmt.setInt(i++, it) }
            if (shopId != null) stmt.setInt(i++, shopId)
            if (before != null) stmt.setLong(i++, before)
            stmt.setInt(i, capped + 1)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                entries.add(TimelineEntry(
                    type = "sms", id = rs.getInt("id"), shopId = rs.getInt("shop_id"),
                    shopName = rs.getString("shop_name"), at = rs.getLong("created_at"),
                    direction = if (rs.getString("direction") == "outbound") "outbound" else "inbound",
                    body = rs.getString("body"), status = rs.getString("status"),
                ))
            }
        }

        val callSql = buildString {
            append("SELECT v.id, v.shop_id, ${shopDisplayNameSql("s").replace('\n', ' ')} AS shop_name, v.started_at, v.ended_at, v.from_phone, v.outcome ")
            append("FROM voice_call v JOIN shops s ON s.id = v.shop_id ")
            append("WHERE s.owner_id = ? AND (v.customer_id = ? OR v.from_phone = ? OR v.to_phone = ?) ")
            append(allowedSql)
            if (shopId != null) append("AND v.shop_id = ? ")
            if (before != null) append("AND v.started_at < ? ")
            append("ORDER BY v.started_at DESC, v.id DESC LIMIT ?")
        }
        connection.prepareStatement(callSql).use { stmt ->
            var i = 1
            stmt.setInt(i++, ownerId); stmt.setInt(i++, customerId); stmt.setString(i++, phone); stmt.setString(i++, phone)
            allowedShopIds?.forEach { stmt.setInt(i++, it) }
            if (shopId != null) stmt.setInt(i++, shopId)
            if (before != null) stmt.setLong(i++, before)
            stmt.setInt(i, capped + 1)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                val started = rs.getLong("started_at")
                val ended = rs.getLong("ended_at").takeIf { !rs.wasNull() }
                entries.add(TimelineEntry(
                    type = "call", id = rs.getInt("id"), shopId = rs.getInt("shop_id"),
                    shopName = rs.getString("shop_name"), at = started,
                    direction = if (rs.getString("from_phone") == phone) "inbound" else "outbound",
                    outcome = rs.getString("outcome"),
                    durationSeconds = ended?.let { ((it - started) / 1000).coerceAtLeast(0) },
                ))
            }
        }

        val sorted = entries.sortedWith(compareByDescending<TimelineEntry> { it.at }.thenBy { it.type }.thenByDescending { it.id })
        val page = sorted.take(capped)
        val more = sorted.size > capped
        return TimelineResponse(page, nextBefore = if (more) page.last().at else null)
    }

    fun getOwnerIdForManager(managerId: Int): Int? {
        connection.prepareStatement("SELECT owner_id FROM managers WHERE id = ?").use { stmt ->
            stmt.setInt(1, managerId)
            val rs = stmt.executeQuery()
            return if (rs.next()) rs.getInt("owner_id").takeIf { !rs.wasNull() && it > 0 } else null
        }
    }

    /**
     * Moves a shop to a different owner tenant by updating its [owner_id].
     * Only the platform admin should call this — not scoped owner sessions.
     * Returns true if a row was actually updated.
     */
    fun reassignShopToOwner(shopId: Int, newOwnerId: Int): Boolean {
        val updated = connection.prepareStatement(
            "UPDATE shops SET owner_id = ? WHERE id = ?"
        ).use { stmt ->
            stmt.setInt(1, newOwnerId)
            stmt.setInt(2, shopId)
            stmt.executeUpdate()
        }
        if (updated > 0) {
            // Keep the blacklist's provenance column with the shop it belongs to. Enforcement,
            // listing and removal all resolve the owner through `shops`, so a stale value here no
            // longer orphans a block — but leaving it wrong would make the audit trail lie.
            connection.prepareStatement(
                "UPDATE phone_blacklist SET owner_id = ? WHERE shop_id = ?"
            ).use { stmt ->
                stmt.setInt(1, newOwnerId)
                stmt.setInt(2, shopId)
                stmt.executeUpdate()
            }
        }
        return updated > 0
    }

    // =========================================================================
    // Owner-scoped read methods (Step 3)
    // These are the safe replacements for the global getAllXxx() calls.
    // Existing global methods are kept for now (Step 11 removes them).
    // =========================================================================

    fun getShopsByOwner(ownerId: Int): List<Shop> {
        val shops = mutableListOf<Shop>()
        connection.prepareStatement(
            "SELECT id, name, address, directions, manager_id FROM shops WHERE owner_id = ?"
        ).use { stmt ->
            stmt.setInt(1, ownerId)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                shops.add(Shop(
                    id        = rs.getInt("id"),
                    name      = rs.getString("name"),
                    address   = rs.getString("address"),
                    directions = rs.getString("directions"),
                    managerId = rs.getInt("manager_id"),
                ))
            }
        }
        return shops
    }

    fun getManagersByOwner(ownerId: Int): List<Manager> {
        val result = mutableListOf<Manager>()
        connection.prepareStatement(
            "SELECT id, name, username, password_hash, phone FROM managers WHERE owner_id = ?"
        ).use { stmt ->
            stmt.setInt(1, ownerId)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                result.add(Manager(
                    id           = rs.getInt("id"),
                    name         = rs.getString("name"),
                    username     = rs.getString("username"),
                    passwordHash = rs.getString("password_hash"),
                    phone        = rs.getString("phone"),
                ))
            }
        }
        return result
    }

    fun getEmployeesByOwner(ownerId: Int): List<Employee> {
        val result = mutableListOf<Employee>()
        connection.prepareStatement(
            "SELECT id, name, phone FROM employees WHERE owner_id = ?"
        ).use { stmt ->
            stmt.setInt(1, ownerId)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                result.add(Employee(
                    id    = rs.getInt("id"),
                    name  = rs.getString("name"),
                    phone = rs.getString("phone"),
                ))
            }
        }
        return result
    }

    fun getServicesByOwner(ownerId: Int): List<Service> {
        val result = mutableListOf<Service>()
        connection.prepareStatement(
            "SELECT id, name, price, duration FROM services WHERE owner_id = ?"
        ).use { stmt ->
            stmt.setInt(1, ownerId)
            val rs = stmt.executeQuery()
            while (rs.next()) {
                result.add(Service(
                    id       = rs.getInt("id"),
                    name     = rs.getString("name"),
                    price    = rs.getDouble("price"),
                    duration = rs.getInt("duration"),
                ))
            }
        }
        return result
    }

    // =========================================================================
    // Owner-scoped insert methods (Step 3)
    // These set owner_id on every new entity so new data is always scoped.
    // =========================================================================

    /** Adds a shop belonging to [ownerId]. Returns the new shop id. */
    fun addShopForOwner(ownerId: Int, name: String, address: String?, directions: String?): Int {
        connection.prepareStatement(
            "INSERT INTO shops (name, address, directions, owner_id) VALUES (?, ?, ?, ?)"
        ).use { stmt ->
            stmt.setString(1, name)
            stmt.setString(2, address)
            stmt.setString(3, directions)
            stmt.setInt(4, ownerId)
            stmt.executeUpdate()
        }
        return connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            if (rs.next()) rs.getInt(1) else -1
        }
    }

    /** Adds a manager belonging to [ownerId]. Returns the new manager id. */
    fun addManagerForOwner(ownerId: Int, name: String, username: String, password: String, phone: String?): Int {
        val hash = BCrypt.hashpw(password, BCrypt.gensalt())
        connection.prepareStatement(
            "INSERT INTO managers (name, username, password_hash, phone, owner_id) VALUES (?, ?, ?, ?, ?)"
        ).use { stmt ->
            stmt.setString(1, name)
            stmt.setString(2, username)
            stmt.setString(3, hash)
            stmt.setString(4, phone)
            stmt.setInt(5, ownerId)
            stmt.executeUpdate()
        }
        return connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            if (rs.next()) rs.getInt(1) else -1
        }
    }

    /** Adds an employee belonging to [ownerId]. Returns the new employee id. */
    fun addEmployeeForOwner(ownerId: Int, name: String, phone: String?): Int {
        connection.prepareStatement(
            "INSERT INTO employees (name, phone, owner_id) VALUES (?, ?, ?)"
        ).use { stmt ->
            stmt.setString(1, name)
            stmt.setString(2, phone)
            stmt.setInt(3, ownerId)
            stmt.executeUpdate()
        }
        return connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            if (rs.next()) rs.getInt(1) else -1
        }
    }

    /** Adds a service belonging to [ownerId]. Returns the new service id. */
    fun addServiceForOwner(ownerId: Int, name: String, price: Double, duration: Int): Int {
        connection.prepareStatement(
            "INSERT INTO services (name, price, duration, owner_id) VALUES (?, ?, ?, ?)"
        ).use { stmt ->
            stmt.setString(1, name)
            stmt.setDouble(2, price)
            stmt.setInt(3, duration)
            stmt.setInt(4, ownerId)
            stmt.executeUpdate()
        }
        return connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            if (rs.next()) rs.getInt(1) else -1
        }
    }

    /**
     * Verifies that a shop belongs to the given owner.
     * Used for owner-scoped authorization checks before any shop operation.
     */
    fun isShopOwnedBy(shopId: Int, ownerId: Int): Boolean {
        connection.prepareStatement(
            "SELECT 1 FROM shops WHERE id = ? AND owner_id = ? LIMIT 1"
        ).use { stmt ->
            stmt.setInt(1, shopId)
            stmt.setInt(2, ownerId)
            return stmt.executeQuery().next()
        }
    }

    /**
     * Verifies that a manager belongs to the given owner.
     */
    fun isManagerOwnedBy(managerId: Int, ownerId: Int): Boolean {
        connection.prepareStatement(
            "SELECT 1 FROM managers WHERE id = ? AND owner_id = ? LIMIT 1"
        ).use { stmt ->
            stmt.setInt(1, managerId)
            stmt.setInt(2, ownerId)
            return stmt.executeQuery().next()
        }
    }

    /**
     * Verifies that an employee belongs to the given owner.
     */
    fun isEmployeeOwnedBy(employeeId: Int, ownerId: Int): Boolean {
        connection.prepareStatement(
            "SELECT 1 FROM employees WHERE id = ? AND owner_id = ? LIMIT 1"
        ).use { stmt ->
            stmt.setInt(1, employeeId)
            stmt.setInt(2, ownerId)
            return stmt.executeQuery().next()
        }
    }

    /**
     * Verifies that a service belongs to the given owner.
     */
    fun isServiceOwnedBy(serviceId: Int, ownerId: Int): Boolean {
        connection.prepareStatement(
            "SELECT 1 FROM services WHERE id = ? AND owner_id = ? LIMIT 1"
        ).use { stmt ->
            stmt.setInt(1, serviceId)
            stmt.setInt(2, ownerId)
            return stmt.executeQuery().next()
        }
    }

    // =========================================================================
    // Step 4 — owner_account CRUD + authentication
    // =========================================================================

    /**
     * Creates an owner account (web-login credentials).
     * Returns the new row id, or -1 on failure.
     */
    fun addOwnerAccount(
        ownerId: Int,
        username: String,
        password: String,
    ): Int {
        val hash = BCrypt.hashpw(password, BCrypt.gensalt())
        val now  = System.currentTimeMillis()
        connection.prepareStatement(
            """INSERT INTO owner_account
               (owner_id, username, password_hash, active, created_at)
               VALUES (?, ?, ?, 1, ?)"""
        ).use { stmt ->
            stmt.setInt(1, ownerId)
            stmt.setString(2, username.trim())
            stmt.setString(3, hash)
            stmt.setLong(4, now)
            stmt.executeUpdate()
        }
        return connection.createStatement().use { s ->
            val rs = s.executeQuery("SELECT last_insert_rowid()")
            if (rs.next()) rs.getInt(1) else -1
        }
    }

    /** Updates non-password fields for an owner account. */
    fun updateOwnerAccount(
        id: Int,
        username: String,
        active: Boolean = true,
    ) {
        connection.prepareStatement(
            """UPDATE owner_account
               SET username = ?, active = ?
               WHERE id = ?"""
        ).use { stmt ->
            stmt.setString(1, username.trim())
            stmt.setInt(2, if (active) 1 else 0)
            stmt.setInt(3, id)
            stmt.executeUpdate()
        }
    }

    /** Sets a new password for an owner account (BCrypt-hashed). */
    fun updateOwnerAccountPassword(id: Int, newPassword: String) {
        val hash = BCrypt.hashpw(newPassword, BCrypt.gensalt())
        connection.prepareStatement("UPDATE owner_account SET password_hash = ? WHERE id = ?").use { stmt ->
            stmt.setString(1, hash)
            stmt.setInt(2, id)
            stmt.executeUpdate()
        }
    }

    /**
     * Authenticates an owner web-login.
     * Returns Pair(ownerId, accountId) on success, null on failure.
     */
    fun authenticateOwnerAccount(username: String, password: String): Pair<Int, Int>? {
        val sql = "SELECT id, owner_id, password_hash FROM owner_account WHERE username = ? AND active = 1 LIMIT 1"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, username.trim())
            val rs = stmt.executeQuery()
            if (rs.next()) {
                val hash = rs.getString("password_hash")
                if (BCrypt.checkpw(password, hash)) {
                    return Pair(rs.getInt("owner_id"), rs.getInt("id"))
                }
            }
        }
        return null
    }

    /** Fetch the owner_account for a given ownerId, or null if none exists. */
    fun getOwnerAccountByOwnerId(ownerId: Int): OwnerAccount? {
        val sql = """SELECT id, owner_id, username, password_hash, active, created_at
                     FROM owner_account WHERE owner_id = ? LIMIT 1"""
        connection.prepareStatement(sql).use { stmt ->
            stmt.setInt(1, ownerId)
            val rs = stmt.executeQuery()
            if (!rs.next()) return null
            return OwnerAccount(
                id               = rs.getInt("id"),
                ownerId          = rs.getInt("owner_id"),
                username         = rs.getString("username"),
                passwordHash     = rs.getString("password_hash"),
                active           = rs.getInt("active") != 0,
                createdAt        = rs.getLong("created_at"),
            )
        }
    }

    // =========================================================================
    // Step 10 — DB indexes for owner_id columns
    // (Called once; CREATE INDEX IF NOT EXISTS is idempotent)
    // =========================================================================

    fun ensureOwnerIndexes() {
        listOf(
            "CREATE INDEX IF NOT EXISTS idx_shops_owner     ON shops(owner_id)",
            "CREATE INDEX IF NOT EXISTS idx_managers_owner  ON managers(owner_id)",
            "CREATE INDEX IF NOT EXISTS idx_employees_owner ON employees(owner_id)",
            "CREATE INDEX IF NOT EXISTS idx_services_owner  ON services(owner_id)",
            "CREATE INDEX IF NOT EXISTS idx_customers_owner ON customers(owner_id)",
            // Star state is looked up by phone for every row of the call and message lists.
            "CREATE INDEX IF NOT EXISTS idx_customers_phone ON customers(phone)",
        ).forEach { sql ->
            try { connection.createStatement().use { it.execute(sql) } } catch (_: Exception) {}
        }
    }






}
