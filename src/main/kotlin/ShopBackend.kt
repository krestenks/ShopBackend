import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.application.*
import io.ktor.server.response.respond
import io.ktor.server.sessions.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.routing.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import org.mindrot.jbcrypt.BCrypt
import chatbot.ChatbotService
import chatbot.ChatbotConfig
import chatbot.chatTestRoutes
import chatbot.chatApiRoutes
import telephony.smsRoutes
import callapp.CallAppRapidApiConfig
import callapp.CallAppRapidApiClient
import callapp.CallAppScreeningService
import asterisk.AmiClient
import asterisk.AriClient
import asterisk.AsteriskAdmin
import asterisk.AsteriskConfig
import asterisk.AsteriskEventHandler
import asterisk.AsteriskProvisioner
import asterisk.AsteriskTelephonyService
import asterisk.DialplanWriter
import asterisk.ModemScanner
import asterisk.ModemFirmwareUpdater
import asterisk.PortCycler
import asterisk.PromptGenerator
import asterisk.QuectelConfigWriter
import asterisk.internalTelephonyRoutes
import telephony.TelephonyService
import kotlinx.coroutines.runBlocking

object ShopBackend {
    @JvmStatic
    fun main(args: Array<String>) {
        println("ShopBackend starting...")

        // ── Env diagnostics ───────────────────────────────────────────────────
        printEnvDiagnostics()

        // Parse CLI args
        val dbPath = parseDbArg(args)
        if (!dbPath.isNullOrBlank()) println("Using database path: $dbPath")

        // Create DB
        // IMPORTANT: don't pass an empty string to DataBase(..), because File("") resolves to the
        // current directory and SQLite will fail with SQLITE_CANTOPEN_ISDIR.
        val db = if (!dbPath.isNullOrBlank()) DataBase(dbPath) else DataBase()
        println("Database initialized.")

        // Ensure owner-scoped DB indexes (idempotent)
        runCatching { db.ensureOwnerIndexes() }
            .onSuccess { println("Owner indexes ensured.") }
            .onFailure { e -> println("Owner index warning: ${e.message}") }
        // Retroactively link historical SMS messages that pre-date the auto-create logic.
        runCatching { db.backfillSmsCustomers() }
            .onFailure { e -> println("SMS customer backfill warning: ${e.message}") }

        // Defensive cleanup: terminate any stale active calls from a previous run.
        // We use a threshold to avoid killing truly ongoing calls during a restart.
        runCatching {
            val terminated = db.terminateActiveCalls(
                olderThanMs = 30 * 60 * 1000L,
                note = "startup_cleanup",
            )
            if (terminated > 0) println("Startup cleanup: terminated $terminated stale active calls")
        }.onFailure { e ->
            println("Startup cleanup error: ${e.message}")
        }

        // LM Studio chatbot (disabled by default: LM Studio runs locally on the
        // dev machine). Set CHATBOT_ENABLED=true to re-enable the test pages/API.
        val chatbotEnabled = System.getenv("CHATBOT_ENABLED")?.equals("true", ignoreCase = true) == true
        val chatbotService: ChatbotService? = if (chatbotEnabled) {
            val chatbotConfig = ChatbotConfig(
                lmStudioUrl = System.getenv("LM_STUDIO_URL") ?: "http://localhost:1234/v1",
                lmStudioModel = System.getenv("LM_MODEL") ?: "essentialai/rnj-1"
            )
            ChatbotService(db, chatbotConfig).also {
                println("Chatbot initialized. LM Studio: ${chatbotConfig.lmStudioUrl}")
            }
        } else {
            println("Chatbot DISABLED — set CHATBOT_ENABLED=true to enable (requires reachable LM Studio).")
            null
        }

        // ── Telephony: self-hosted Asterisk/Quectel GSM stack ────────────────
        val asteriskConfig = AsteriskConfig.fromEnv()
        val amiClient = AmiClient(asteriskConfig).also { it.start() }
        // All outbound SMS route through here: serialized per modem + held until the line is idle,
        // to avoid AT-port contention that can wedge a modem in "Dialing" (see SmsQueue).
        val smsQueue = asterisk.SmsQueue(amiClient)
        // Records call-blocking events to the admin log and SMSes the admin (see ReliabilityAlerter).
        val reliabilityAlerter = asterisk.ReliabilityAlerter(db, asteriskConfig, amiClient, smsQueue)
        AsteriskEventHandler(amiClient, db).start()
        val ariClient = AriClient(asteriskConfig, amiClient)
        val modemScanner = ModemScanner(db, asteriskConfig, amiClient)
        // Hoisted so the deferred-reload drain below can reach it: a trunk-config change that
        // arrives while a GSM call is up is withheld rather than dropping the call, and applied
        // once the box is idle.
        val quectelConfigWriter = QuectelConfigWriter(asteriskConfig, amiClient)
        val provisioner = AsteriskProvisioner(
            db = db,
            config = asteriskConfig,
            ariClient = ariClient,
            quectelConfigWriter = quectelConfigWriter,
            dialplanWriter = DialplanWriter(asteriskConfig, amiClient),
            promptGenerator = PromptGenerator(asteriskConfig),
            modemScanner = modemScanner,
        )
        val firmwareUpdater = ModemFirmwareUpdater()
        val asteriskAdmin = AsteriskAdmin(
            config = asteriskConfig,
            amiClient = amiClient,
            provisioner = provisioner,
            modemScanner = modemScanner,
            portCycler = PortCycler(modemScanner, db, amiClient, { firmwareUpdater.activeUnit() != null }),
            firmwareUpdater = firmwareUpdater,
        )
        val telephonyService: TelephonyService = AsteriskTelephonyService(amiClient, asteriskConfig, db, smsQueue)
        println("[Telephony] Asterisk AMI ${asteriskConfig.amiHost}:${asteriskConfig.amiPort}, configs in ${asteriskConfig.configPath}")

        // Startup pass: once AMI is up, re-resolve each assigned SIM's current device
        // (ttyUSB numbers change across reboots) and re-provision, so trunks come back
        // on the right ports without any manual config. No-op until SIMs are assigned.
        Thread({
            var waited = 0
            while (!amiClient.connected && waited < 60) { Thread.sleep(1000); waited++ }
            // Always provision: internal intercom endpoints exist for every shop
            // (SIM or not); GSM trunks regenerate from whichever SIMs are assigned.
            if (amiClient.connected) {
                runBlocking { runCatching { provisioner.provisionAllConfigured() }
                    .onFailure { println("[Telephony] startup provisioning failed: ${it.message}") } }
            }
        }, "telephony-startup").apply { isDaemon = true }.start()

        // Reachability alerting: text managers on their normal phone numbers when a shop has an
        // on-duty manager but none are SIP-reachable (silent "line busy"). No push-wake, so the
        // SMS is the out-of-band nudge to reopen the app. See [SipReachabilityMonitor].
        SipReachabilityMonitor(db, asteriskConfig, amiClient, smsQueue, reliabilityAlerter).start()

        // Auto-recover a GSM modem wedged in a call state (chan_quectel lost a hangup → stuck
        // "Dialing" → all calls fail until restarted), and flag down modems. See [ModemStuckWatchdog].
        ModemStuckWatchdog(
            amiClient, reliabilityAlerter,
            // When restarts can't recover a down modem, re-scan by IMSI and move ONLY the confirmed-
            // down trunk(s) — self-heals a stale device path after a USB re-enumeration (2026-09-05)
            // without ever rewriting a working trunk on the strength of a scan (2026-09-12).
            resyncDevices = { downShops -> provisioner.resyncModemDevices(downShops) },
        ).start()

        // Alert when a modem drops off USB without the backend causing it. See [ModemUsbDropoutMonitor].
        asterisk.ModemUsbDropoutMonitor(db, amiClient, reliabilityAlerter, { firmwareUpdater.activeUnit() != null }).start()

        // Detect one-way audio on an answered manager call — the phone's mic uplink goes dead so the
        // customer hears silence and hangs up (~15 s in, logs as OPERATOR_BRIDGED cause=31). Asterisk
        // doesn't drop it and the modem is fine, so it was invisible until customers complained.
        // See [OneWayAudioMonitor].
        OneWayAudioMonitor(amiClient, reliabilityAlerter).start()

        // If the backend does not answer the dialplan's routing request, the call is connected
        // anyway — with the blacklist and opening hours bypassed — and leaves NO voice_call row,
        // because the row is written by the endpoint that did not answer. The dialplan's FAILOPEN
        // log line is the only trace; this turns it into a reliability event and one admin SMS.
        // See [FailOpenLogWatch]. Read-only: it cannot hang up, restart or reconfigure anything.
        asterisk.FailOpenLogWatch(db, reliabilityAlerter).start()

        // Once a day, refresh each Lebara shop's prepaid balance so a low balance surfaces as a
        // top-up nudge in the manager app (see [LebaraBalanceMonitor] + the balance-alerts endpoint).
        LebaraBalanceMonitor(db, telephonyService, amiClient).start()

        // Unified health snapshot (per-shop call-readiness) behind /health, plus the dormant
        // last-resort Asterisk auto-restart. See [SystemHealthMonitor].
        val systemHealthMonitor = SystemHealthMonitor(db, asteriskConfig, amiClient, reliabilityAlerter).also { it.start() }

        // Instantiate route handlers
        val webAdmin = WebAdmin(db, telephonyService, asteriskAdmin)
        val customerApi = CustomerApi(db, telephonyService)
        val mobileApi = MobileApi(db, telephonyService, asteriskAdmin)

        // Customer retention needs a durable last-activity stamp, because communication retention
        // deletes the SMS/call rows it used to be inferred from. Reconstruct it once from whatever
        // evidence survives; customers with none stay NULL and are never deleted.
        run {
            val stamped = db.backfillCustomerActivity()
            println("[Retention] $stamped customers have a last-activity stamp; " +
                    "those without one are never flagged for deletion.")
            // Raise every shop to the two-year window, once. Raising only, so it cannot delete
            // anything that the previous setting would have kept.
            val raised = db.raiseCustomerRetentionToTwoYearsOnce()
            when {
                raised > 0 -> println("[Retention] Raised customer retention to 730 days on $raised shop(s).")
                raised == 0 -> println("[Retention] All shops already at or above 730 days.")
            }
        }

        // Call-recording directory. Not fatal if it cannot be prepared: a recording that cannot
        // be written is a missing file, never a failed call.
        if (asterisk.CallRecordingPaths.ensureDirectory()) {
            val active = db.listCallRecordingRules().count { it.isLive() }
            println("[Recording] Directory ready at ${asterisk.CallRecordingPaths.directory}; " +
                    "$active number(s) currently being recorded.")
        }

        // Background cleanup
        startCleanupScheduler(db)
        startDeferredReloadDrain(quectelConfigWriter)

        // Optional CallApp phone-name screening (set CALLAPP_RAPIDAPI_KEY env var to enable)
        val callAppApiKey = System.getenv("CALLAPP_RAPIDAPI_KEY")
        val callAppScreening: CallAppScreeningService? = if (!callAppApiKey.isNullOrBlank()) {
            val callAppConfig = CallAppRapidApiConfig(apiKey = callAppApiKey)
            val callAppClient = CallAppRapidApiClient(callAppConfig)
            // Repair for the 2026-10-04 incident: drop rows where a rejected request (HTTP 429 /
            // other non-2xx) was cached as a not-found, wiping the customer's name. Costs one
            // fresh lookup each, which is the only way to get the destroyed names back.
            val misfiled = db.deleteMisfiledHttpErrorScreenings()
            if (misfiled > 0) {
                println("[CallApp] Repaired $misfiled screening rows that had cached an HTTP " +
                        "error as a not-found; they will be re-screened (1 request each).")
            }
            CallAppScreeningService(db = db, client = callAppClient).also { svc ->
                startCallAppScreeningScheduler(svc)
                println("[CallApp] Screening enabled. host=${callAppConfig.host} timeout=${callAppConfig.timeoutMs}ms — scheduler: first run in 30s, then every 6h.")
            }
        } else {
            println("[CallApp] Screening DISABLED — CALLAPP_RAPIDAPI_KEY not set.")
            null
        }

        // Optional inbound-SMS translation via a self-hosted model on the tailnet (Ollama, LM
        // Studio, …). Set TRANSLATE_LLM_URL to an OpenAI-compatible endpoint to enable; per shop,
        // translation only runs when the shop's staff language (sms_translate_lang) is also set.
        val translateUrl = System.getenv("TRANSLATE_LLM_URL")?.trim()
        val translationService: telephony.TranslationService? = if (!translateUrl.isNullOrBlank()) {
            val translationConfig = telephony.TranslationConfig(
                url = translateUrl,
                danishUrl = System.getenv("TRANSLATE_DANISH_URL")?.trim()?.takeIf { it.isNotBlank() },
                // TRANSLATE_PROMPT_STYLE=hy_mt for Hy-MT models; any other value is the instruction prompt.
                promptStyle = if (System.getenv("TRANSLATE_PROMPT_STYLE")?.trim().equals("hy_mt", ignoreCase = true))
                    telephony.PromptStyle.HY_MT else telephony.PromptStyle.INSTRUCTION,
                model = System.getenv("TRANSLATE_LLM_MODEL")?.trim()?.takeIf { it.isNotBlank() } ?: "gemma2:9b",
                // Ollama native /api/chat with think:false (skips the reasoning pass). Set
                // TRANSLATE_OLLAMA_THINK_OFF=false for non-Ollama backends (LM Studio, llama.cpp).
                ollamaThinkOff = System.getenv("TRANSLATE_OLLAMA_THINK_OFF")?.trim()?.toBooleanStrictOrNull() ?: true,
            )
            telephony.TranslationService(translationConfig).also {
                println("[Translate] Inbound-SMS translation enabled. endpoint=${translationConfig.url} model=${translationConfig.model}")
            }
        } else {
            println("[Translate] Inbound-SMS translation DISABLED — TRANSLATE_LLM_URL not set.")
            null
        }

        // Push-wake (FCM) — no-op logger until Firebase creds are configured.
        val pushService = telephony.PushService.fromEnv()

        // Server
        val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
        val host = "0.0.0.0"

        println("ShopBackend listening on $host:$port")

        embeddedServer(Netty, port = port, host = host) {
            install(ContentNegotiation) {
                // ignoreUnknownKeys so the app can add report fields (e.g. signal metrics) without
                // 400ing against an older backend — previously any unknown key blinded the whole
                // sip-report path, which forced field-smuggling hacks app-side.
                json(Json { prettyPrint = false; ignoreUnknownKeys = true })
            }
            // Range requests, so an <audio> player can seek within a recording instead of only
            // streaming it from the start. Also makes the APK downloads resumable, which is a
            // side benefit rather than the reason.
            install(io.ktor.server.plugins.partialcontent.PartialContent)
            install(io.ktor.server.plugins.autohead.AutoHeadResponse)

            install(Sessions) {
                // Sign every session cookie. An unsigned `cookie<T>(name)` is plaintext and
                // unauthenticated, so an ADMIN_SESSION cookie could simply be hand-written by
                // anyone who can reach this port — which on the tailnet includes every manager
                // handset. Signing is what makes "only the admin" an enforced statement rather
                // than an aspirational one.
                //
                // No `cookie.secure = true`: the backend is served over plain HTTP inside the
                // WireGuard tailnet, so requiring Secure would break every login. The transport
                // is encrypted by the tailnet, not by TLS.
                val signingKey = io.ktor.util.hex(db.getOrCreateSessionSigningKey())
                fun <T : Any> CookieSessionBuilder<T>.harden() {
                    cookie.path = "/"
                    cookie.httpOnly = true
                    cookie.extensions["SameSite"] = "Lax"
                    transform(SessionTransportTransformerMessageAuthentication(signingKey))
                }
                cookie<WebAdmin.AdminSession>("ADMIN_SESSION") { harden() }
                cookie<WebAdmin.OwnerSession>("OWNER_SESSION") { harden() }
                cookie<WebAdmin.ImpersonationSession>("IMPERSONATION_SESSION") { harden() }
                cookie<SetupAppRoutes.SetupAppSession>("SETUP_APP_SESSION") { harden() }
            }
            JwtConfig.install(this, db)

            routing {
                // Liveness/health snapshot for the external backstop + at-a-glance ops.
                // Unauthenticated on purpose (no sensitive data); 200 when every covered shop is
                // call-ready, 503 otherwise.
                //
                // Do NOT gate an automatic restart on the STATUS CODE (`curl -fsS` and friends).
                // 503 is a readiness verdict about shops and phones, much of which is outside this
                // process — a manager letting their phone die would restart the backend, and a
                // backend restart re-provisions and can reload chan_quectel, dropping calls fleet-
                // wide. The deployed backstop (standby/health-check.sh) is correct: it treats ANY
                // HTTP response as alive and only acts when the process stops answering entirely.
                // Liveness is "did it reply", not "did it reply 200". See docs/recovery-code-rules.md.
                get("/health") {
                    val snap = systemHealthMonitor.snapshot
                    call.respond(
                        if (snap.ok) io.ktor.http.HttpStatusCode.OK else io.ktor.http.HttpStatusCode.ServiceUnavailable,
                        snap,
                    )
                }
                route("/") {
                    webAdmin.setupRoutes(this)
                    financialReportRoutes(db)
                }
                route("/api") { customerApi.setupRoutes(this) }
                // MobileApi defines its own absolute paths like /api/mobile/...
                // so we mount it at root to avoid /mobile/api/mobile/... double-prefix.
                mobileApi.setupRoutes(this)

                // Mobile financial reports (JWT token in query param for WebView)
                mobileFinancialReportRoutes(db)

                // Self-hosted Android APK update endpoints (JWT authenticated)
                appUpdateRoutes()

                // Simple installer page for provisioning new handsets (session + HTML form)
                SetupAppRoutes(db, amiClient = amiClient).install(this)

                // Chatbot test pages/API (LM Studio) — only when enabled.
                if (chatbotService != null) {
                    chatTestRoutes(db, chatbotService)
                    chatApiRoutes(db, chatbotService)
                }
                smsRoutes(db, telephonyService, callAppScreening, translationService)

                // Asterisk dialplan → backend callbacks (inbound SMS/call, menu actions, provisioning)
                internalTelephonyRoutes(db, asteriskConfig, provisioner, telephonyService, callAppScreening, translationService, pushService)
            }
        }.start(wait = true)
    }

    /** Prints each relevant env var with the first 4 chars visible and the rest masked. */
    private fun printEnvDiagnostics() {
        val vars = listOf(
            "PORT",
            "PUBLIC_BASE_URL",
            "PUBLIC_BOOKING_URL",
            "CALLAPP_RAPIDAPI_KEY",
            "ADMIN_USERNAME",
            "ADMIN_PASSWORD",
            "LM_STUDIO_URL",
            "LM_MODEL",
            "TRANSLATE_LLM_URL",
            "TRANSLATE_LLM_MODEL",
            "ASTERISK_AMI_SECRET",
            "ASTERISK_ARI_PASSWORD",
            "ASTERISK_INTERNAL_SECRET",
        )
        println("──── Environment ────────────────────────────────")
        for (name in vars) {
            val value = System.getenv(name)
            val display = when {
                value.isNullOrBlank() -> "missing"
                // Neither the prefix nor the exact length: both narrow a brute force, and this
                // line went into the journal on every restart for ADMIN_PASSWORD, the AMI and ARI
                // secrets, the internal secret and the CallApp key.
                else                  -> "set"
            }
            println("  $name = $display")
        }
        println("─────────────────────────────────────────────────")
    }

    private fun parseDbArg(args: Array<String>): String? {
        val key = "--db"
        for (i in args.indices) {
            val a = args[i]
            if (a == key && i + 1 < args.size) {
                return args[i + 1]
            }
            if (a.startsWith("$key=")) {
                return a.substringAfter('=')
            }
        }
        return null
    }

    /**
     * Runs [CallAppScreeningService.screenPendingCustomers] every 6 hours.
     * The first run is delayed by 30 seconds so startup I/O settles first.
     */
    private fun startCallAppScreeningScheduler(service: CallAppScreeningService) {
        val tf = ThreadFactory { r ->
            Thread(r, "callapp-screening").apply { isDaemon = true }
        }
        val executor = Executors.newSingleThreadScheduledExecutor(tf)
        executor.scheduleAtFixedRate({
            try {
                runBlocking { service.screenPendingCustomers() }
            } catch (e: Exception) {
                println("[CallAppScreening] Scheduler error: ${e.message}")
            }
        }, 30, 6 * 60 * 60L, TimeUnit.SECONDS)
    }

    /**
     * Drains a chan_quectel reload that was withheld because a GSM call was in progress.
     *
     * The reload re-inits every trunk on the box, so a trunk-config change arriving mid-call is
     * written to disk but not applied (audit finding 4). This retries every minute and applies it
     * the moment the box is idle — so correctness is delayed by up to a minute instead of costing
     * somebody their call.
     */
    private fun startDeferredReloadDrain(writer: asterisk.QuectelConfigWriter) {
        val tf = ThreadFactory { r -> Thread(r, "quectel-reload-drain").apply { isDaemon = true } }
        Executors.newSingleThreadScheduledExecutor(tf).scheduleAtFixedRate({
            try {
                writer.applyPendingReloadIfIdle()
            } catch (t: Throwable) {
                // Throwable, not Exception: scheduleAtFixedRate cancels the task permanently on any
                // escaped throwable, and an Error here would silently end the drain for the life of
                // the process — after which a withheld reload is owed forever, with no log line.
                println("[Asterisk] deferred reload drain error: ${t.message}")
            }
        }, 60, 60, TimeUnit.SECONDS)
    }

    private fun startCleanupScheduler(db: DataBase) {
        val tf = ThreadFactory { r ->
            Thread(r, "cleanup-scheduler").apply { isDaemon = true }
        }
        val executor = Executors.newSingleThreadScheduledExecutor(tf)
        executor.scheduleAtFixedRate({
            try {
                db.deleteOldBookingTokens()

                // Also clear stuck active calls (e.g. if hangup events were missed).
                val terminated = db.terminateActiveCalls(
                    olderThanMs = 30 * 60 * 1000L,
                    note = "scheduled_cleanup",
                )
                if (terminated > 0) println("Cleanup: terminated $terminated stale active calls")

                // Data-retention: delete old SMS + call logs, then run the two-stage customer
                // retention (flag long-inactive profiles, delete after the grace period).
                val commsDeleted = db.deleteExpiredCommunications()
                val retention = db.runCustomerRetention()
                if (commsDeleted > 0) {
                    println("[DataRetention] Deleted $commsDeleted communications.")
                }
                if (retention.flagged + retention.unflagged + retention.deleted > 0) {
                    println("[Retention] Customers: ${retention.flagged} newly flagged, " +
                            "${retention.unflagged} un-flagged (active again), " +
                            "${retention.deleted} deleted after ${retention.graceDays}d grace " +
                            "(inactivity window ${retention.inactivityDays}d, " +
                            "${retention.skippedUnknown} skipped with unknown last activity).")
                }

                // Call recordings: finalise finished files (size + SHA-256), and delete the ones
                // past their age window. Deletion is age-based only and never touches a preserved
                // recording; low disk stops NEW recordings instead of deleting evidence.
                val rec = asterisk.CallRecordingReaper.run(db)
                if (rec.isInteresting()) {
                    println("[Recording] Sweep: ${rec.finalised} finalised, ${rec.noAudio} with no " +
                            "audio, ${rec.deleted} deleted (${rec.freedBytes / (1024 * 1024)} MB " +
                            "freed), ${rec.preservedKept} preserved and kept, " +
                            "${rec.deleteFailed} could not be deleted.")
                }

                // The screening cache has no FK cascade, so pruned customers leave rows behind.
                val orphanScreenings = db.deleteOrphanCallAppScreeningRows()
                if (orphanScreenings > 0) {
                    println("[CallApp] Pruned $orphanScreenings orphan screening rows.")
                }
            } catch (e: Exception) {
                println("Error during cleanup: ${e.message}")
            }
        }, 0, 1, TimeUnit.HOURS)
    }
}
