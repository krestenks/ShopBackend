import asterisk.CheckStatus
import asterisk.ModemReadiness
import io.ktor.http.*
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.html.*
import io.ktor.server.http.content.resources
import io.ktor.server.http.content.static
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import kotlinx.html.*
import org.mindrot.jbcrypt.BCrypt
import shared.components.BookingUI
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class WebAdmin(
    private val db: DataBase,
    private val telephonyService: telephony.TelephonyService,
    private val asteriskAdmin: asterisk.AsteriskAdmin? = null,
) {

    data class AdminSession(val username: String)

    private val callPoolMatrix = CallPoolMatrix(db)

    /** Session stored for an authenticated owner web-login. */
    data class OwnerSession(val ownerId: Int, val ownerName: String)

    /**
     * Set by the platform admin to "impersonate" a specific owner.
     * While this cookie is present, /admin/... pages filter data to the impersonated owner.
     * The owner admin login also creates this session so the same pages work for owners.
     */
    data class ImpersonationSession(val ownerId: Int, val ownerName: String)

    private data class NavItem(val href: String, val label: String, val icon: String)

    private fun HTML.adminPage(
        call: ApplicationCall,
        titleText: String,
        subtitle: String? = null,
        activePath: String? = null,
        bodyContent: FlowContent.() -> Unit,
    ) {
        head {
            meta { charset = "utf-8" }
            meta {
                name = "viewport"
                content = "width=device-width, initial-scale=1"
            }
            title { +titleText }
            link(rel = "stylesheet", href = "/static/admin.css", type = "text/css")
        }
        body {
            div("layout") {
                adminSidebar(activePath)

                div("main") {
                    // ── Impersonation banner (shown on every admin page when active) ──
                    val impersonating = call.sessions.get<ImpersonationSession>()
                    if (impersonating != null) {
                        div(classes = "panel") {
                            style = "background:#33122a;border-left:4px solid #f0ad4e;margin-bottom:16px;padding:10px 16px;"
                            p {
                                span { style = "font-weight:bold"; +"🎭 Viewing as owner: ${impersonating.ownerName} (id=${impersonating.ownerId})" }
                                +"  "
                                a(href = "/admin/exit-owner", classes = "btn") { +"Exit impersonation" }
                                +" "
                                a(href = "/owner", classes = "btn") { +"Open Owner Portal →" }
                            }
                        }
                    }
                    div("page-header") {
                        div {
                            h1("page-title") { +titleText }
                            if (!subtitle.isNullOrBlank()) {
                                p("page-subtitle") { +subtitle }
                            }
                        }
                    }
                    bodyContent()
                }
            }
        }
    }

    /** Timestamps in admin pages: Europe/Copenhagen, same pattern used throughout. */
    private fun fmtTs(ms: Long): String = java.time.Instant.ofEpochMilli(ms)
        .atZone(java.time.ZoneId.of("Europe/Copenhagen"))
        .format(DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm"))

    private suspend fun ApplicationCall.respondAdminPage(
        titleText: String,
        subtitle: String? = null,
        activePath: String? = null,
        bodyContent: FlowContent.() -> Unit,
    ) {
        respondHtml {
            adminPage(
                call = this@respondAdminPage,
                titleText = titleText,
                subtitle = subtitle,
                activePath = activePath,
                bodyContent = bodyContent,
            )
        }
    }

    // ── Owner-portal HTML page wrapper (Step 13) ──────────────────────────────
    private fun HTML.ownerPage(
        session: OwnerSession,
        titleText: String,
        activePath: String? = null,
        bodyContent: FlowContent.() -> Unit,
    ) {
        head {
            meta { charset = "utf-8" }
            meta { name = "viewport"; content = "width=device-width, initial-scale=1" }
            title { +"$titleText — ${session.ownerName}" }
            link(rel = "stylesheet", href = "/static/admin.css", type = "text/css")
        }
        body {
            div("layout") {
                div("sidebar") {
                    div("brand") {
                        div {
                            div("brand-title") { +session.ownerName }
                            div("brand-sub") { +"Owner Portal" }
                        }
                    }
                    val nav = listOf(
                        NavItem("/owner", "Dashboard", "🏠"),
                        NavItem("/owner/shops", "Shops", "🏪"),
                        NavItem("/owner/employees", "Employees", "👥"),
                        NavItem("/owner/services", "Services", "🧾"),
                        NavItem("/owner/managers", "Managers", "🧑‍💼"),
                    )
                    div("nav") {
                        for (item in nav) {
                            a(href = item.href, classes = if (activePath == item.href) "active" else null) {
                                span { +item.icon }; span { +item.label }
                            }
                        }
                        div("spacer") {}
                        a(href = "/owner-logout") { span { +"🚪" }; span { +"Logout" } }
                    }
                }
                div("main") {
                    div("page-header") {
                        div { h1("page-title") { +titleText } }
                    }
                    bodyContent()
                }
            }
        }
    }

    private suspend fun ApplicationCall.respondOwnerPage(
        session: OwnerSession,
        titleText: String,
        activePath: String? = null,
        bodyContent: FlowContent.() -> Unit,
    ) {
        respondHtml { ownerPage(session, titleText, activePath, bodyContent) }
    }

    /**
     * When the platform admin is impersonating an owner, returns that owner's id.
     * Null means the admin is viewing the global (unfiltered) platform view.
     */
    private fun ApplicationCall.impersonatedOwnerId(): Int? =
        sessions.get<ImpersonationSession>()?.ownerId

    fun setupRoutes(routing: Route) {
        routing {
            static("/static") {
                resources("static")
            }

            sharedBookingRoutes(db, telephonyService) // <- Include shared routes

            get("/login") {
                call.respondHtml {
                    head {
                        meta { charset = "utf-8" }
                        meta {
                            name = "viewport"
                            content = "width=device-width, initial-scale=1"
                        }
                        title { +"Admin Login" }
                        link(rel = "stylesheet", href = "/static/admin.css", type = "text/css")
                    }
                    body {
                        div("center") {
                            div("card") {
                                h2 { +"Admin Login" }
                                p("hint") { +"Sign in to manage shops, staff and services." }
                                form(action = "/login", method = FormMethod.post) {
                                    label { +"Username" }
                                    textInput { name = "username"; autoComplete = false }
                                    label { +"Password" }
                                    passwordInput { name = "password"; autoComplete = false }
                                    br()
                                    submitInput(classes = "btn primary") { value = "Login" }
                                }
                            }
                        }
                    }
                }
            }

            post("/login") {
                val params = call.receiveParameters()
                val username = params["username"] ?: ""
                val password = params["password"] ?: ""

                // Credentials come from backend.env so the password can change without a rebuild.
                //
                // There used to be a fallback to a hardcoded BCrypt hash of "1234" whenever
                // ADMIN_PASSWORD was unset. That is removed: a deploy that lost the env var would
                // silently accept a password that is public knowledge, on a backend that gates
                // customer data and (soon) call recordings.
                //
                // With no password configured, login now refuses everyone. Deliberately we fail
                // closed on LOGIN rather than refusing to start: the dialplan CURLs this process on
                // every inbound call, so exiting would be a far worse failure than a locked admin
                // UI. Calls keep working; only the web admin is unavailable, and it says why.
                val envUser = System.getenv("ADMIN_USERNAME")?.trim()?.takeIf { it.isNotBlank() }
                val envPass = System.getenv("ADMIN_PASSWORD")?.trim()?.takeIf { it.isNotBlank() }

                val allowedAdminUsername = envUser ?: "admin"

                if (envPass == null) {
                    println("[WebAdmin/login] REFUSED: ADMIN_PASSWORD is not set, so no password " +
                            "can be accepted. Set it in backend.env and restart. Calls are unaffected.")
                }

                // Constant-time compare so a wrong password cannot be narrowed down by timing.
                val passwordOk = envPass != null &&
                        java.security.MessageDigest.isEqual(
                            password.toByteArray(Charsets.UTF_8),
                            envPass.toByteArray(Charsets.UTF_8),
                        )

                println("[WebAdmin/login] attempt username='$username' " +
                        "envUser=${envUser ?: "(none)"} envPassSet=${envPass != null} " +
                        "usernameMatch=${username == allowedAdminUsername} passwordOk=$passwordOk")

                if (username == allowedAdminUsername && passwordOk) {
                    println("[WebAdmin/login] SUCCESS username='$username'")
                    call.sessions.set(AdminSession(username))
                    call.respondRedirect("/")
                } else {
                    println("[WebAdmin/login] FAILED username='$username'")
                    call.respondHtml {
                        head {
                            meta { charset = "utf-8" }
                            meta {
                                name = "viewport"
                                content = "width=device-width, initial-scale=1"
                            }
                            title { +"Admin Login" }
                            link(rel = "stylesheet", href = "/static/admin.css", type = "text/css")
                        }
                        body {
                            div("center") {
                                div("card") {
                                    h2 { +"Admin Login" }
                                    p("hint") { +"Invalid credentials." }
                                    a(href = "/login", classes = "btn") { +"Try again" }
                                }
                            }
                        }
                    }
                }
            }

            get("/logout") {
                call.sessions.clear<AdminSession>()
                call.respondRedirect("/login")
            }

            intercept(ApplicationCallPipeline.Plugins) {
                val path = call.request.path()

                // Public customer booking endpoints must NOT require admin login.
                // Otherwise booking links sent by SMS (/api/book?token=...) redirect to /login.
                val isPublic = path == "/login"
                        || path == "/owner-login"
                        || path.startsWith("/api/book")
                        || path.startsWith("/api/booking/")
                        || path.startsWith("/api/shops")
                        || path.startsWith("/api/employees")
                        || path.startsWith("/api/services")
                        || path.startsWith("/api/timeslots")
                        || path.startsWith("/static/")

                // Owner-login portal pages are public; owner-portal pages require OwnerSession.
                val isOwnerPortal = path.startsWith("/owner/") || path == "/owner"

                if (!isPublic) {
                    if (isOwnerPortal) {
                        if (call.sessions.get<OwnerSession>() == null) {
                            call.respondRedirect("/owner-login")
                            finish()
                        }
                    } else if (call.sessions.get<AdminSession>() == null) {
                        call.respondRedirect("/login")
                        finish()
                    }
                }
            }

            get("/") {
                val owners = db.getAllOwners()
                call.respondAdminPage(
                    titleText = "Dashboard",
                    subtitle = "Platform-admin view — manage all data and tenants",
                    activePath = "/",
                ) {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"📋 Platform admin" }
                            p { +"Use the navigation to manage global data." }
                            ul {
                                li { +"Shops: address, manager, voice config and opening hours" }
                                li { +"Employees: assign shop + services" }
                                li { +"Services: prices and duration" }
                                li { +"Managers: admin + app logins" }
                            }
                        }
                        div("panel") {
                            h3 { +"🏢 Owners (${owners.size} tenant${if (owners.size != 1) "s" else ""})" }
                            p { +"Each owner is an isolated shop-chain tenant with their own logins." }
                            if (owners.isEmpty()) {
                                p("hint") { +"No owners yet. Create one below." }
                            } else {
                                table {
                                    thead { tr { th { +"Name" }; th { +"Active" }; th { +"Login" }; th { +"Actions" } } }
                                    tbody {
                                        for (o in owners) {
                                            val acct = db.getOwnerAccountByOwnerId(o.id)
                                            tr {
                                                td { +o.name }
                                                td { span("badge ${if (o.active) "ok" else "warn"}") { +(if (o.active) "Yes" else "No") } }
                                                td {
                                                    if (acct != null) span("badge ok") { +acct.username }
                                                    else span("badge warn") { +"No login" }
                                                }
                                                td {
                                                    div("actions") {
                                                        a(href = "/admin/owners/edit?id=${o.id}", classes = "btn") { +"Edit" }
                                                        a(href = "/admin/switch-owner/${o.id}", classes = "btn") { +"View as owner" }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            br()
                            div("actions") {
                                a(href = "/admin/owners", classes = "btn primary") { +"🏢 Manage owners" }
                                +" "
                                a(href = "/owner-login", classes = "btn") { +"Owner Portal login →" }
                            }
                        }
                    }
                }
            }

            get("/telephony/setup") {
                val shops = db.getAllShops()
                val trunkStates = asteriskAdmin?.amiClient?.quectelDeviceStates().orEmpty()
                val tmsg = call.request.queryParameters["tmsg"]
                // Scanning holds the AT ports briefly; do it off the request thread.
                val modems = if (asteriskAdmin != null && call.request.queryParameters["scan"] == "1") {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { asteriskAdmin.modemScanner.scan(includeRadio = true) }
                } else emptyList()

                call.respondAdminPage(
                    titleText = "Telephony setup",
                    subtitle = "Assign SIMs to shops (self-hosted Asterisk)",
                    activePath = "/telephony/setup",
                ) {
                    if (!tmsg.isNullOrBlank()) div("panel") { p { b { +tmsg } } }

                    // ── Reachability alerts ──────────────────────────────────
                    div("panel") {
                        h3 { +"Reachability alerts" }
                        p("hint") {
                            +"When a shop has an on-duty manager but no reachable phone line, the "
                            +"system texts that shop's managers (from the shop's SIM). This admin "
                            +"number always gets the alert too. National (51951735) or +45… format; "
                            +"leave blank to disable the admin copy."
                        }
                        form(action = "/telephony/alert-phone", method = FormMethod.post) {
                            label { +"Admin alert phone" }
                            textInput { name = "phone"; value = db.getSipAlertAdminPhone() ?: ""; placeholder = "e.g. 51951735" }
                            br()
                            submitInput(classes = "btn primary") { value = "Save admin alert number" }
                        }
                        p { a(href = "/reliability", classes = "btn") { +"📋 View reliability log" } }
                    }

                    // ── Detected modems / SIMs ───────────────────────────────
                    div("panel") {
                        h3 { +"Modems / SIMs" }
                        if (asteriskAdmin == null) {
                            p { +"Telephony is not enabled on this backend." }
                        } else {
                            p("hint") {
                                +"Each modem is identified by its SIM's IMSI. Assign a SIM to a shop and the backend resolves the device and provisions automatically. "
                                +"Numbers aren't readable from these SIMs — use \"Test SMS\" to a phone you can read, then enter the number on the shop's row below."
                            }
                            p { a(href = "/telephony/setup?scan=1", classes = "btn primary") { +"🔄 Scan modems" } }
                            if (call.request.queryParameters["scan"] == "1") {
                                if (modems.isEmpty()) {
                                    p { +"No EC25 modems detected (running on the phone server?)." }
                                } else {
                                    table {
                                        thead { tr {
                                            th { +"USB" }; th { +"IMSI" }; th { +"IMEI" }; th { +"Provider" }
                                            th { +"Signal" }; th { +"Firmware" }; th { +"Audio" }; th { +"Readiness" }; th { +"State" }; th { +"Device" }; th { +"Assigned" }; th { +"Assign / Test" }
                                        } }
                                        tbody {
                                            val unassignedShops = shops.filter { db.getShopTelephonyConfig(it.id).imsi.isNullOrBlank() }
                                            for (m in modems) {
                                                val usable = !m.alsaDevice.isNullOrBlank()
                                                tr {
                                                    td { code { +m.usbPort } }
                                                    td { +(m.imsi ?: m.error ?: "-") }
                                                    td { +(m.imei ?: "-") }
                                                    td { +(m.provider ?: "-") }
                                                    td { +(m.signal ?: "-") }
                                                    td { code { +(m.firmware ?: "-") } }
                                                    // No ALSA card = USB audio class off in the modem's
                                                    // firmware. Such a modem still reports a healthy IMSI,
                                                    // signal and firmware, so without this column it looks
                                                    // assignable while chan_quectel can never connect it.
                                                    td {
                                                        if (usable) span("badge ok") { +"ok" }
                                                        else span("badge warn") { +"UAC off" }
                                                    }
                                                    // Readiness is read only for a modem that no trunk holds;
                                                    // probing a held port could lose a hangup in chan_quectel.
                                                    td {
                                                        if (m.checks.isEmpty()) {
                                                            span("hint") { +(if (m.held) "Not read: the trunk holds the port." else "Not read.") }
                                                        } else {
                                                            if (ModemReadiness.isReady(m.checks)) span("badge ok") { +"ready" }
                                                            else span("badge warn") { +"not ready" }
                                                            ul {
                                                                for (c in m.checks.filter { it.status != CheckStatus.OK }) {
                                                                    li { b { +"${c.name} (${c.status.name.lowercase()}): " }; +c.reason }
                                                                }
                                                            }
                                                        }
                                                    }
                                                    td { +(m.trunkState ?: "-") }
                                                    td { +(m.atDevice ?: "-") }
                                                    td { +(m.assignedShopName ?: "(unassigned)") }
                                                    td {
                                                        if (!usable) {
                                                            p("hint") {
                                                                +"No audio device — this modem cannot carry a line. Enable USB audio, then rescan: "
                                                            }
                                                            p { code { +"AT+QCFG=\"usbcfg\",0x2C7C,0x0125,1,1,1,1,1,0,1" } }
                                                            p { code { +"AT+CFUN=1,1" } }
                                                        }
                                                        if (usable && m.imsi != null && m.assignedShopId == null && unassignedShops.isNotEmpty()) {
                                                            form(action = "/telephony/assign", method = FormMethod.post) {
                                                                hiddenInput { name = "imsi"; value = m.imsi }
                                                                select {
                                                                    name = "shopId"
                                                                    option { value = ""; +"— shop —" }
                                                                    for (s in unassignedShops) option { value = s.id.toString(); +s.name }
                                                                }
                                                                submitInput(classes = "btn") { value = "Assign" }
                                                            }
                                                        }
                                                        form(action = "/telephony/test-sms", method = FormMethod.post) {
                                                            hiddenInput { name = "usbPort"; value = m.usbPort }
                                                            textInput { name = "to"; placeholder = "+45… (your phone)" }
                                                            submitInput(classes = "btn") { value = "Test SMS" }
                                                        }
                                                        // Prepare applies the fixable settings; it refuses when a trunk holds the modem.
                                                        if (!m.held && m.checks.any { it.status == CheckStatus.FIXABLE }) {
                                                            form(action = "/telephony/modem/prepare", method = FormMethod.post) {
                                                                style = "display:inline"
                                                                hiddenInput { name = "usbPort"; value = m.usbPort }
                                                                submitInput(classes = "btn") { value = "Prepare" }
                                                            }
                                                        }
                                                        // Power cycle switches the hub port off and on; it refuses while a trunk may be on a call.
                                                        form(action = "/telephony/modem/power-cycle", method = FormMethod.post) {
                                                            style = "display:inline"
                                                            attributes["onsubmit"] =
                                                                "return confirm('Switch the USB port of modem ${m.usbPort} off and on? The modem is gone for about 20 seconds.')"
                                                            hiddenInput { name = "usbPort"; value = m.usbPort }
                                                            submitInput(classes = "btn") { value = "Power cycle" }
                                                        }
                                                        // Force is for a trunk stuck in a state such as Dialing. It still refuses while Asterisk shows a channel of the trunk.
                                                        if (m.held) {
                                                            form(action = "/telephony/modem/power-cycle", method = FormMethod.post) {
                                                                style = "display:inline"
                                                                attributes["onsubmit"] =
                                                                    "return confirm('Force: switch the USB port of ${m.usbPort} off and on although its trunk is not Free? It is refused if Asterisk has a channel of that trunk.')"
                                                                hiddenInput { name = "usbPort"; value = m.usbPort }
                                                                hiddenInput { name = "force"; value = "1" }
                                                                submitInput(classes = "btn danger") { value = "Force" }
                                                            }
                                                        }
                                                        // Firmware update — only for UNASSIGNED modems (never flash a live shop line).
                                                        if (m.assignedShopId == null) {
                                                            form(action = "/telephony/modem/firmware-update", method = FormMethod.post) {
                                                                // All attributes MUST be set before any child element (kotlinx.html streams).
                                                                style = "display:inline"
                                                                attributes["onsubmit"] =
                                                                    "return confirm('Flash firmware on modem ${m.usbPort}?\\n\\nThis takes ~5 minutes. Do NOT unplug or power off the modem or the server during the update — interrupting it can BRICK the modem.')"
                                                                hiddenInput { name = "usbPort"; value = m.usbPort }
                                                                submitInput(classes = "btn danger") { value = "Update FW" }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // ── Shop readiness ───────────────────────────────────────
                    div("panel") {
                        h3 { +"Shops" }
                        table {
                            thead { tr {
                                th { +"Shop" }; th { +"IMSI" }; th { +"Number" }; th { +"Device" }
                                th { +"Trunk" }; th { +"Provisioned" }; th { +"Actions" }
                            } }
                            tbody {
                                for (s in shops) {
                                    val tele = db.getShopTelephonyConfig(s.id)
                                    tr {
                                        td { +s.name }
                                        td { +(tele.imsi ?: "(none)") }
                                        td { +(tele.phoneNumber ?: "(missing)") }
                                        td { +(tele.modemDataDevice ?: "-") }
                                        td { +(trunkStates["shop${s.id}"] ?: "-") }
                                        td {
                                            span("badge ${if (tele.provisionedAt != null) "ok" else "warn"}") {
                                                +(if (tele.provisionedAt != null) "Yes" else "No")
                                            }
                                        }
                                        td {
                                            a(href = "/telephony/shop?id=${s.id}", classes = "btn") { +"Manage line" }
                                            if (!tele.imsi.isNullOrBlank() && asteriskAdmin != null) {
                                                +" "
                                                // The test takes up to 45 s: it waits for chan_quectel to report a failed send.
                                                form(action = "/telephony/line/test", method = FormMethod.post) {
                                                    style = "display:inline"
                                                    hiddenInput { name = "shopId"; value = s.id.toString() }
                                                    textInput { name = "to"; placeholder = "+45… (your phone)" }
                                                    submitInput(classes = "btn") { value = "Test line" }
                                                }
                                                +" "
                                                form(action = "/telephony/unassign", method = FormMethod.post) {
                                                    style = "display:inline"
                                                    hiddenInput { name = "shopId"; value = s.id.toString() }
                                                    submitInput(classes = "btn danger") { value = "Unassign" }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            get("/managers") {
                val impOwnerId = call.impersonatedOwnerId()
                val managers = if (impOwnerId != null) db.getManagersByOwner(impOwnerId) else db.getAllManagers()
                call.respondAdminPage(
                    titleText = "Managers",
                    subtitle = "Admin users and mobile app credentials",
                    activePath = "/managers",
                ) {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"All managers" }
                            table {
                                thead {
                                    tr {
                                        th { +"ID" }
                                        th { +"Name" }
                                        th { +"Phone" }
                                        th { +"Username" }
                                        th { +"Actions" }
                                    }
                                }
                                tbody {
                                    for (manager in managers) {
                                        tr {
                                            td { +manager.id.toString() }
                                            td { +manager.name }
                                            td { +manager.phone.toString() }
                                            td { +manager.username }
                                            td {
                                                div("actions") {
                                                    a(href = "/managers/edit?id=${manager.id}", classes = "btn") { +"Edit" }
                                                    a(href = "/managers/delete?id=${manager.id}", classes = "btn danger") {
                                                        onClick = "return confirm('Delete manager ${manager.name}?')"
                                                        +"Delete"
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        div("panel") {
                            h3 { +"Add new manager" }
                            form(action = "/managers/add", method = FormMethod.post) {
                                label { +"Full name" }
                                textInput { name = "name"; placeholder = "Jane Doe" }

                                label { +"Username" }
                                textInput { name = "username"; placeholder = "manager01" }

                                label { +"Password" }
                                passwordInput { name = "password"; placeholder = "Password" }

                                label { +"Phone (optional)" }
                                textInput { name = "phone"; placeholder = "+45 12 34 56 78" }

                                br()
                                submitInput(classes = "btn primary") { value = "Add manager" }
                            }
                        }
                    }
                }
            }

            get("/availability") {
                val impOwnerId = call.impersonatedOwnerId()
                val managers = if (impOwnerId != null) db.getManagersByOwner(impOwnerId) else db.getAllManagers()
                val shops = if (impOwnerId != null) db.getShopsByOwner(impOwnerId) else db.getAllShops()
                val dutyById = managers.associate { it.id to db.isManagerOnDuty(it.id) }
                val nameById = managers.associate { it.id to it.name }
                // Latest per-phone telemetry (signal / battery / Android throttle state), reported on
                // the app's SIP watchdog tick. Empty for phones on an app build that predates it.
                val sigById = runCatching { db.getAllManagerSignals().associateBy { it.managerId } }
                    .getOrDefault(emptyMap())
                val nowMs = System.currentTimeMillis()

                fun FlowContent.dutyBadge(on: Boolean, label: String) {
                    span {
                        style = "display:inline-block;margin:2px 6px 2px 0;padding:2px 8px;border-radius:10px;" +
                            "font-size:12px;white-space:nowrap;" +
                            if (on) "background:#e6f4ea;color:#137333;" else "background:#f1f3f4;color:#5f6368;"
                        +("${if (on) "🟢" else "⚪"} $label")
                    }
                }

                val muted = "color:#5f6368;"
                val danger = "color:#b3261e;font-weight:600;"

                /** Signal / battery / connection-health / last-seen cells for a manager's phone. */
                fun TR.telemetryCells(mid: Int) {
                    val s = sigById[mid]
                    if (s == null) {
                        repeat(3) { td { span { style = muted; +"—" } } }
                        td { span { style = muted; +"no report" } }
                        return
                    }
                    // Signal
                    td {
                        if (s.level == null && s.dbm == null && s.rsrp == null) {
                            span { style = muted; +(s.transport ?: "—") }
                        } else {
                            +("📶 " + (s.level?.let { "$it/4" } ?: "?"))
                            (s.dbm ?: s.rsrp)?.let { +" ($it dBm)" }
                            s.transport?.let { span { style = muted; +" · $it" } }
                        }
                    }
                    // Battery
                    td {
                        val p = s.batteryPct
                        if (p == null) { span { style = muted; +"—" } } else {
                            val low = p < 20 && s.batteryCharging != true
                            span {
                                if (low) style = danger
                                val icon = if (s.batteryCharging == true) "🔌" else if (low) "🪫" else "🔋"
                                +"$icon $p%"
                            }
                        }
                    }
                    // Connection health (Android throttle warnings)
                    td {
                        if (s.dozeWhitelisted == null && s.bgRestricted == null && s.powerSave == null) {
                            span { style = muted; +"—" }
                        } else {
                            val warns = buildList {
                                if (s.dozeWhitelisted == false) add("Doze off")
                                if (s.bgRestricted == true) add("bg-restricted")
                                if (s.powerSave == true) add("power-save")
                                if (s.dataSaver == "on") add("data-saver")
                            }
                            if (warns.isEmpty()) span { style = "color:#137333;"; +"✓ OK" }
                            else span { style = danger; +("⚠ " + warns.joinToString(", ")) }
                        }
                    }
                    // Last seen
                    td {
                        val mins = (nowMs - s.updatedAt) / 60000
                        span {
                            if (mins >= 5) style = danger
                            +when {
                                mins < 1 -> "just now"
                                mins < 60 -> "${mins}m ago"
                                mins < 1440 -> "${mins / 60}h ago"
                                else -> "${mins / 1440}d ago"
                            }
                        }
                    }
                }

                call.respondAdminPage(
                    titleText = "Availability",
                    subtitle = "Who is on duty (receiving calls) right now",
                    activePath = "/availability",
                ) {
                    val onCount = dutyById.values.count { it }
                    div("panel") {
                        h3 { +"Manager duty & phone health" }
                        p("hint") {
                            +"$onCount of ${managers.size} manager(s) on duty. Managers set duty in the app (Availability), or on the Duty and pools page; no row yet = on duty by default. "
                            +"Signal / battery / connection come from each phone's ~60s report — \"—\" means the phone is on an older app build that doesn't send it, and a stale \"last seen\" or red warning flags a phone likely to miss calls."
                        }
                        table {
                            thead { tr {
                                th { +"Manager" }; th { +"Status" }; th { +"Signal" }
                                th { +"Battery" }; th { +"Connection" }; th { +"Last seen" }
                            } }
                            tbody {
                                for (m in managers.sortedByDescending { dutyById[it.id] == true }) {
                                    tr {
                                        td {
                                            +m.name
                                            sigById[m.id]?.appVersion?.let {
                                                div { style = "color:#5f6368;font-size:11px;"; +"app $it" }
                                            }
                                        }
                                        td { dutyBadge(dutyById[m.id] == true, if (dutyById[m.id] == true) "On duty" else "Off duty") }
                                        telemetryCells(m.id)
                                    }
                                }
                                if (managers.isEmpty()) tr { td { colSpan = "6"; +"No managers." } }
                            }
                        }
                    }

                    div("panel") {
                        h3 { +"Coverage by shop" }
                        p("hint") { +"Managers who can receive each shop's calls (primary + call pool) and their duty. A shop with nobody on duty falls back to the shop's own line." }
                        table {
                            thead { tr { th { +"Shop" }; th { +"Covering managers" }; th { +"On duty" } } }
                            tbody {
                                for (shop in shops.sortedBy { it.id }) {
                                    val coverIds = db.getManagerIdsForShop(shop.id)
                                    val onHere = coverIds.count { dutyById[it] == true }
                                    tr {
                                        td { +shop.name }
                                        td {
                                            if (coverIds.isEmpty()) span { style = "color:#5f6368;"; +"— none —" }
                                            for (mid in coverIds.sortedByDescending { dutyById[it] == true }) {
                                                dutyBadge(dutyById[mid] == true, nameById[mid] ?: "Manager $mid")
                                            }
                                        }
                                        td {
                                            if (coverIds.isNotEmpty() && onHere == 0) {
                                                span { style = "color:#b3261e;font-weight:600;"; +"⚠ none" }
                                            } else {
                                                +"$onHere"
                                            }
                                        }
                                    }
                                }
                                if (shops.isEmpty()) tr { td { colSpan = "3"; +"No shops." } }
                            }
                        }
                    }
                }
            }


            post("/managers/add") {
                val params = call.receiveParameters()
                val name = params["name"] ?: ""
                val username = params["username"] ?: ""
                val password = params["password"] ?: ""
                val phone = params["phone"]
                // A manager MUST have an owner: every owner-scoped query filters on
                // `owner_id = ?`, which never matches NULL, so an ownerless manager is invisible
                // to the owner pages and is dropped from a shop's call pool the next time that
                // shop is saved there. Use the impersonated owner, or the sole owner when there
                // is exactly one; never create an ownerless manager.
                val ownerId = call.impersonatedOwnerId() ?: db.getAllOwners().singleOrNull()?.id
                if (ownerId == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        "Cannot add a manager without an owner - impersonate/select an owner first " +
                            "(there is no single default owner to fall back to).",
                    )
                    return@post
                }
                db.addManagerForOwner(ownerId, name, username, password, phone)
                // New manager needs an mgr{id} SIP identity + from-mgr{id} context.
                asteriskAdmin?.let { adm -> runCatching { adm.provisioner.reprovisionRouting() } }
                call.respondRedirect("/managers")
            }

            get("/managers/edit") {
                val manager_id = call.request.queryParameters["id"]?.toIntOrNull()
                if (manager_id == null) {
                    call.respondRedirect("/managers")
                    return@get
                }
                val impOwnerId = call.impersonatedOwnerId()
                if (impOwnerId != null && !db.isManagerOwnedBy(manager_id, impOwnerId)) {
                    call.respondRedirect("/managers")
                    return@get
                }
                val manager = db.getManagerById(manager_id)
                if (manager == null) {
                    call.respondRedirect("/managers")
                    return@get
                }
                call.respondAdminPage(
                    titleText = "Edit manager",
                    subtitle = manager.name,
                    activePath = "/managers",
                ) {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"Details" }
                            form(action = "/managers/edit", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = manager.id.toString() }

                                label { +"Full name" }
                                textInput {
                                    name = "name"
                                    id = "name"
                                    value = manager.name
                                    placeholder = "Manager's full name"
                                }

                                label { +"Phone number" }
                                textInput {
                                    name = "phone"
                                    id = "phone"
                                    value = manager.phone.toString()
                                    placeholder = "e.g., +45 1234 5678"
                                }

                                label { +"Username (for login)" }
                                textInput {
                                    name = "username"
                                    id = "username"
                                    value = manager.username
                                    placeholder = "e.g., manager01"
                                }

                                br()
                                label {
                                    checkBoxInput { name = "web_admin_access"; checked = db.getManagerWebAdminAccess(manager.id) }
                                    +" Allow opening the web backend (admin UI) inside the app"
                                }
                                p("hint") { +"Off by default. When on, this manager's app shows an \"Admin\" item that opens this site over the tunnel (they still log in here)." }

                                label {
                                    checkBoxInput { name = "can_manage_pools"; checked = db.getManagerCanManagePools(manager.id) }
                                    +" Can manage duty and call pools in the app"
                                }
                                p("hint") { +"Off by default. When on, this manager's app shows \"Call pools\" for the shops this manager sees." }

                                label {
                                    checkBoxInput { name = "owner_manager"; checked = db.getManagerIsOwnerManager(manager.id) }
                                    +" Owner manager: sees and changes the call pools of every shop of the owner in the app"
                                }
                                p("hint") { +"Off by default. Without it a manager sees only the shops where they are primary manager or in the call pool, and the customers, therapists and messages of those shops." }

                                br()
                                submitInput(classes = "btn primary") { value = "Save changes" }
                            }
                        }

                        div("panel") {
                            h3 { +"📱 Mobile App Login" }
                            val appUser = db.getManagerAppAccountUsername(manager_id!!)
                            if (appUser != null) { p { +"App username: "; b { +appUser } } }
                            else { p { em { +"No app login set yet." } } }
                            form(action = "/managers/app-login", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = manager_id.toString() }
                                label { +"App username" }
                                textInput { name = "app_username"; value = appUser ?: ""; placeholder = "App username" }
                                label { +"New password" }
                                passwordInput { name = "app_password"; placeholder = "New password (required to change)" }
                                br()
                                submitInput(classes = "btn primary") { value = "Save App Login" }
                            }
                            if (appUser != null) {
                                form(action = "/managers/app-login/remove", method = FormMethod.post) {
                                    hiddenInput { name = "id"; value = manager_id.toString() }
                                    br()
                                    submitInput(classes = "btn danger") { value = "Remove App Login" }
                                }
                                form(action = "/managers/force-logout", method = FormMethod.post) {
                                    hiddenInput { name = "id"; value = manager_id.toString() }
                                    submitInput(classes = "btn danger") {
                                        value = "🚨 Force Logout Phone"
                                        attributes["onclick"] = "return confirm('Force logout the manager phone? The current session will be revoked immediately.')"
                                    }
                                }
                            }
                        }
                    }
                }
            }

            post("/managers/app-login") {
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                val u = params["app_username"]?.trim().orEmpty()
                val p = params["app_password"].orEmpty()
                if (id != null && u.isNotBlank() && p.isNotBlank()) db.setManagerAppAccount(id, u, p)
                call.respondRedirect("/managers/edit?id=$id")
            }

            post("/managers/app-login/remove") {
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                if (id != null) db.removeManagerAppAccount(id)
                call.respondRedirect("/managers/edit?id=$id")
            }

            post("/managers/force-logout") {
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                if (id != null) {
                    db.bumpAppAccountTokenVersion("manager", id)
                    println("[WebAdmin/ForceLogout] Force-logged out manager $id")
                }
                call.respondRedirect("/managers/edit?id=$id")
            }

            // POST route: update manager in DB
            post("/managers/edit") {
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                val name = params["name"] ?: ""
                val phone = params["phone"] ?: ""
                val username = params["username"] ?: ""
                val impOwnerId = call.impersonatedOwnerId()
                if (id != null) {
                    if (impOwnerId == null || db.isManagerOwnedBy(id, impOwnerId)) {
                        db.updateManager(id, name, phone, username)
                        db.setManagerWebAdminAccess(id, params["web_admin_access"] == "on")
                        db.setManagerCanManagePools(id, params["can_manage_pools"] == "on")
                        db.setManagerIsOwnerManager(id, params["owner_manager"] == "on")
                    }
                }
                call.respondRedirect("/managers")
            }

            // ── Call-pool membership, one manager at a time ──────────────────
            // Changing a pool through /shops/edit means re-posting the whole shop form, and
            // setShopPool replaces the pool outright, so a caller that omits a field blanks it
            // and a caller that omits a manager drops them. These two routes change exactly one
            // membership and touch nothing else.
            post("/managers/pool/add") { changePool(call, add = true) }
            post("/managers/pool/remove") { changePool(call, add = false) }

            // Duty decides whether a pooled manager is actually rung. Managers normally set it
            // themselves in the app; this route sets it for a manager who has no phone yet, or
            // who must be taken out of rotation from here.
            post("/managers/duty") { changeDuty(call) }

            // Duty and call pools of every manager for every shop, on one page.
            get("/managers/matrix") { respondCallPoolMatrix(call) }
            post("/managers/matrix") {
                val params = call.receiveParameters()
                val changes = parseMatrixChanges(params)
                val (msg, err) = try {
                    val applied = callPoolMatrix.apply(call.impersonatedOwnerId(), changes)
                    if (applied.poolChanged) {
                        asteriskAdmin?.let { adm -> runCatching { adm.provisioner.reprovisionRouting() } }
                    }
                    val lines = applied.lines
                    lines.forEach { println("[Pools] by=web-admin $it") }
                    (if (lines.isEmpty()) "Nothing changed." else "Saved: " + lines.joinToString("; ") + ".") to null
                } catch (e: CallPoolMatrix.RefusedException) {
                    null to "Not saved: ${e.message}"
                }
                respondCallPoolMatrix(call, msg, err)
            }

            get("/managers/delete") {
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                val impOwnerId = call.impersonatedOwnerId()
                if (id != null) {
                    if (impOwnerId == null || db.isManagerOwnedBy(id, impOwnerId)) {
                        db.deleteManager(id)
                        // Drop the mgr{id} endpoint + regenerate (they're gone from covering sets now).
                        asteriskAdmin?.let { adm -> runCatching { adm.provisioner.removeManager(id) } }
                    }
                }
                call.respondRedirect("/managers")
            }


            // Code for shops
            get("/shops") {
                val impOwnerId = call.impersonatedOwnerId()
                val shops = if (impOwnerId != null) db.getShopsByOwner(impOwnerId) else db.getAllShops()
                val managers = (if (impOwnerId != null) db.getManagersByOwner(impOwnerId) else db.getAllManagers()).associateBy { it.id }

                call.respondAdminPage(
                    titleText = "Shops",
                    subtitle = "Shop details, managers, employees and voice config",
                    activePath = "/shops",
                ) {
                    div("panel") {
                        div("actions") {
                            a(href = "/shops/add", classes = "btn primary") { +"Add new shop" }
                        }
                        table {
                            thead {
                                tr {
                                    th { +"ID" }
                                    th { +"Name" }
                                    th { +"Address" }
                                    th { +"Manager" }
                                    th { +"Employees" }
                                    th { +"Actions" }
                                }
                            }
                            tbody {
                                for (shop in shops) {
                                    val shopEmployees = db.getEmployeesForShop(shop.id)
                                    tr {
                                        td { +shop.id.toString() }
                                        td { +shop.name }
                                        td { +(shop.address ?: "") }
                                        td {
                                            val mgr = shop.managerId?.let { managers[it] }
                                            +(mgr?.name ?: "Unassigned")
                                        }
                                        td {
                                            if (shopEmployees.isEmpty()) {
                                                span("badge") { +"No employees" }
                                            } else {
                                                ul {
                                                    shopEmployees.forEach {
                                                        li { +"${it.name} (${it.phone ?: "-"})" }
                                                    }
                                                }
                                            }
                                        }
                                        td {
                                            div("actions") {
                                                a(href = "/shops/edit?id=${shop.id}", classes = "btn") { +"Edit" }
                                                a(href = "/shops/delete?id=${shop.id}", classes = "btn danger") {
                                                    onClick = "return confirm('Delete shop ${shop.name}?')"
                                                    +"Delete"
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            get("/shops/add") {
                call.respondAdminPage(
                    titleText = "Add shop",
                    subtitle = "Create a new shop",
                    activePath = "/shops",
                ) {
                    div("panel") {
                        form(action = "/shops/add", method = FormMethod.post) {
                            label { +"Shop name" }
                            p("hint") { +"Shown in the app and used in confirmations." }
                            textInput { name = "name"; placeholder = "Shop Name" }
                            label { +"Address" }
                            p("hint") { +"Will be included in booking confirmation SMS." }
                            textInput { name = "address"; placeholder = "Address" }
                            label { +"Directions" }
                            p("hint") { +"Arrival instructions (door code, parking, floor, etc.). Will be included in booking confirmation SMS." }
                            textArea { name = "directions"; placeholder = "Directions" }
                            br()
                            submitInput(classes = "btn primary") { value = "Add shop" }
                        }
                    }
                }
            }

            post("/shops/add") {
                val params = call.receiveParameters()
                val name = params["name"] ?: ""
                val address = params["address"] ?: ""
                val directions = params["directions"] ?: ""
                // A shop MUST have an owner: the app's owner-scope auth guard 403s on any shop with a
                // null owner_id, which logs the manager out of screens that list it (observed
                // 2026-09-08: shop6 was created ownerless via the old `else db.addShop(...)` path,
                // breaking the Phone Status screen). Use the impersonated owner, or the sole owner if
                // there's exactly one; never create an ownerless shop.
                val ownerId = call.impersonatedOwnerId() ?: db.getAllOwners().singleOrNull()?.id
                if (ownerId == null) {
                    call.respondText(
                        "Cannot add a shop without an owner — impersonate/select an owner first " +
                            "(there is no single default owner to fall back to).",
                        status = HttpStatusCode.BadRequest,
                    )
                    return@post
                }
                db.addShopForOwner(ownerId, name, address, directions)
                call.respondRedirect("/shops")
            }

            get("/shops/delete") {
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                val impOwnerId = call.impersonatedOwnerId()
                if (id != null) {
                    if (impOwnerId == null || db.isShopOwnedBy(id, impOwnerId)) {
                        db.deleteShop(id)
                        asteriskAdmin?.let { adm -> runCatching { adm.provisioner.deprovisionShop(id) } }
                    }
                }
                call.respondRedirect("/shops")
            }

            get("/shops/edit") {
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                if (id == null) {
                    call.respondRedirect("/shops")
                    return@get
                }
                val impOwnerId = call.impersonatedOwnerId()
                if (impOwnerId != null && !db.isShopOwnedBy(id, impOwnerId)) {
                    return@get call.respondRedirect("/shops")
                }
                val shop = db.getShopById(id) ?: return@get call.respondRedirect("/shops")
                val managers = if (impOwnerId != null) db.getManagersByOwner(impOwnerId) else db.getAllManagers()
                val voiceConfig = db.getShopVoiceConfig(id)
                db.ensureDefaultShopOpeningHours(id)
                val openingHours = db.getShopOpeningHours(id).associateBy { it.dayOfWeek }

                fun fmt(min: Int): String {
                    val h = min / 60
                    val m = min % 60
                    return "%02d:%02d".format(h, m)
                }

                call.respondAdminPage(
                    titleText = "Edit shop",
                    subtitle = shop.name,
                    activePath = "/shops",
                ) {
                    div("panel") {
                        form(action = "/shops/edit", method = FormMethod.post) {
                            hiddenInput { name = "id"; value = shop.id.toString() }
                            label { +"Shop name" }
                            p("hint") { +"Shown in the app and used in confirmations." }
                            textInput { name = "name"; value = shop.name }
                            br()
                            br()
                            label { +"Address" }
                            p("hint") { +"Will be included in booking confirmation SMS." }
                            textInput { name = "address"; value = shop.address ?: "" }
                            br()
                            label { +"Directions" }
                            p("hint") { +"Arrival instructions (door code, parking, floor, etc.). Will be included in booking confirmation SMS." }
                            textArea { name = "directions"; +(shop.directions ?: "") }
                            br()
                            label { +"Assign Manager (primary): " }
                            select {
                                name = "managerId"
                                option { value = ""; +"Unassigned" }
                                for (mgr in managers) {
                                    option {
                                        value = mgr.id.toString()
                                        if (mgr.id == shop.managerId) selected = true
                                        +mgr.name
                                    }
                                }
                            }
                            br(); br()
                            label { +"Call pool (additional managers who can receive this shop's calls):" }
                            p("hint") { +"When on duty, every checked manager (plus the primary) rings for this shop's calls and sees its messages." }
                            run {
                                val pool = db.getShopPoolManagerIds(id).toSet()
                                for (mgr in managers) {
                                    div {
                                        checkBoxInput {
                                            name = "poolManagerIds"
                                            value = mgr.id.toString()
                                            checked = mgr.id in pool
                                        }
                                        +(" " + mgr.name)
                                    }
                                }
                            }

                            hr()
                            h3 { +"Voice / Welcome message" }

                            label { +"Business name" }
                            textInput {
                                name = "business_name"
                                value = voiceConfig.businessName ?: ""
                                placeholder = "My Salon"
                            }
                            br(); br()

                            label { +"Welcome message (OPEN):" }
                            br()
                            textArea {
                                name = "welcome_open_message"
                                style = "width: 100%; height: 80px;"
                                +voiceConfig.welcomeOpenMessage
                            }
                            br(); br()

                            label { +"Welcome message (CLOSED):" }
                            br()
                            textArea {
                                name = "welcome_closed_message"
                                style = "width: 100%; height: 80px;"
                                +voiceConfig.welcomeClosedMessage
                            }
                            br(); br()

                            label { +"Price list SMS footer (appended after generated price list):" }
                            br()
                            p("hint") { +"Text appended at the end when the manager taps 'Send price list' in the messaging interface. Leave blank for no footer." }
                            textArea {
                                name = "sms_price_list_footer"
                                style = "width: 100%; height: 60px;"
                                +(voiceConfig.smsPriceListFooter ?: "")
                            }
                            br(); br()

                            label { +"Translate incoming SMS to (staff language):" }
                            br()
                            p("hint") { +"When set, incoming customer texts are auto-translated into this language for the staff to read. The original is always kept. Requires the translation model to be configured on the server." }
                            select {
                                name = "sms_translate_lang"
                                val current = voiceConfig.smsTranslateLang ?: ""
                                listOf(
                                    "" to "Off (no translation)",
                                    "th" to "Thai",
                                    "da" to "Danish",
                                    "en" to "English",
                                ).forEach { (code, labelText) ->
                                    option {
                                        value = code
                                        if (code == current) selected = true
                                        +labelText
                                    }
                                }
                            }

                            hr()
                            h3 { +"Incoming calls" }
                            hiddenInput { name = "reject_withheld_form"; value = "1" }
                            label {
                                checkBoxInput {
                                    name = "reject_withheld_callers"
                                    checked = voiceConfig.rejectWithheldCallers
                                }
                                +" Reject callers who withhold their number"
                            }
                            p("hint") {
                                +("They are hung up on immediately and never ring the phone. The attempt still "
                                  + "appears in the call log. Off by default — these are usually real customers.")
                            }
                            br()

                            h3 { +"Data retention (per shop)" }
                            p("hint") {
                                +("Communication history (SMS + calls) is deleted outright once it is older than its window. "
                                  + "Customer profiles are handled separately and more carefully: after the configured period "
                                  + "with no activity they are only FLAGGED, listed for review, and deleted "
                                  + "$CUSTOMER_DELETION_GRACE_DAYS days later. Any call, SMS or booking in the meantime clears "
                                  + "the flag. The two windows are independent — keeping customers for years no longer "
                                  + "requires keeping every message.")
                            }
                            label { +"Communication history — keep for (days)" }
                            br()
                            numberInput {
                                name = "communication_retention_days"
                                value = voiceConfig.communicationRetentionDays.toString()
                                min = "1"; max = "36500"; step = "1"
                            }
                            p("hint") { +"Default: 5 days. SMS messages and ended calls older than this are deleted from the database." }
                            br()
                            label { +"Customer profile — flag after (days without activity)" }
                            br()
                            numberInput {
                                name = "customer_retention_days"
                                value = voiceConfig.customerRetentionDays.toString()
                                min = "1"; max = "36500"; step = "1"
                            }
                            p("hint") {
                                +("Default: 730 days (two years). The most lenient setting across all shops applies, so "
                                  + "one shop cannot delete a customer another shop still considers active. Customers whose "
                                  + "last activity is unknown are never flagged.")
                            }
                            br()
                            a(href = "/customers/flagged") { +"Review customers flagged for deletion →" }

                            hr()
                            h3 { +"Opening hours" }

                            table {
                                fun row(dow: Int, labelText: String) {
                                    val row = openingHours[dow]
                                    tr {
                                        td { +labelText }
                                        td {
                                            checkBoxInput {
                                                name = "oh_${dow}_closed"
                                                if (row?.closed == true) checked = true
                                            }
                                            +" Closed"
                                        }
                                        td {
                                            +"Open: "
                                            textInput {
                                                name = "oh_${dow}_open"
                                                value = fmt(row?.openMinute ?: (9 * 60))
                                                placeholder = "09:00"
                                            }
                                        }
                                        td {
                                            +"Close: "
                                            textInput {
                                                name = "oh_${dow}_close"
                                                value = fmt(row?.closeMinute ?: (17 * 60))
                                                placeholder = "17:00"
                                            }
                                        }
                                    }
                                }
                                row(1, "Mon")
                                row(2, "Tue")
                                row(3, "Wed")
                                row(4, "Thu")
                                row(5, "Fri")
                                row(6, "Sat")
                                row(7, "Sun")
                            }

                            br()
                            submitInput(classes = "btn primary") { value = "Save Changes" }
                        }

                        hr()
                        h3 { +"📱 Mobile App Login (in-shop use)" }
                        val shopAppUser = db.getShopAppAccountUsername(id)
                        if (shopAppUser != null) { p { +"App username: "; b { +shopAppUser } } }
                        else { p { em { +"No in-shop app login set yet." } } }
                        form(action = "/shops/app-login", method = FormMethod.post) {
                            hiddenInput { name = "id"; value = id.toString() }
                            textInput { name = "app_username"; value = shopAppUser ?: ""; placeholder = "App username" }
                            +" "
                            passwordInput { name = "app_password"; placeholder = "New password (required to change)" }
                            +" "
                            submitInput(classes = "btn primary") { value = "Save App Login" }
                        }
                        if (shopAppUser != null) {
                            form(action = "/shops/app-login/remove", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                submitInput(classes = "btn danger") { value = "Remove App Login" }
                            }
                            form(action = "/shops/force-logout", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                submitInput(classes = "btn danger") {
                                    value = "🚨 Force Logout Phone"
                                    attributes["onclick"] = "return confirm('Force logout the shop phone? The current session will be revoked immediately.')"
                                }
                            }
                        }

                        // ── Phone line (summary; full controls live on the dedicated line page) ──
                        if (asteriskAdmin != null) {
                            val tele = db.getShopTelephonyConfig(id)
                            val trunkName = asteriskAdmin.config.trunkName(id)
                            val trunkState = asteriskAdmin.amiClient.quectelDeviceStates()[trunkName]
                            hr()
                            h3 { +"📡 Phone line" }
                            p("hint") {
                                if (tele.imsi.isNullOrBlank()) {
                                    +"No SIM assigned yet."
                                } else {
                                    +"Number: "; b { +(tele.phoneNumber ?: "unknown") }
                                    tele.carrier?.let { +"  •  carrier: $it" }
                                    +"  •  trunk: "
                                    +(if (!asteriskAdmin.amiClient.connected) "AMI offline" else trunkState ?: "not loaded")
                                    +"  •  provisioned: "
                                    +(tele.provisionedAt?.let {
                                        java.time.Instant.ofEpochMilli(it)
                                            .atZone(java.time.ZoneId.of("Europe/Copenhagen"))
                                            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                                    } ?: "never")
                                }
                            }
                            a(href = "/telephony/shop?id=$id", classes = "btn primary") { +"Manage phone line →" }
                        }

                        // ── Owner / Tenant reassignment (platform admin only, not when impersonating) ──
                        if (impOwnerId == null) {
                            hr {}
                            h3 { +"🏢 Owner / Tenant" }
                            val currentOwnerId = db.getOwnerIdForShop(id)
                            val currentOwner = currentOwnerId?.let { db.getOwnerById(it) }
                            val allOwners = db.getAllOwners()
                            p {
                                +"Currently owned by: "
                                b { +(currentOwner?.name ?: "Unknown (id=$currentOwnerId)") }
                            }
                            form(action = "/admin/shops/reassign", method = FormMethod.post) {
                                hiddenInput { name = "shopId"; value = id.toString() }
                                select {
                                    name = "newOwnerId"
                                    for (owner in allOwners) {
                                        option {
                                            value = owner.id.toString()
                                            if (owner.id == currentOwnerId) selected = true
                                            +"${owner.name} (id=${owner.id})"
                                        }
                                    }
                                }
                                +" "
                                submitInput(classes = "btn") {
                                    value = "Move to owner"
                                    attributes["onclick"] = "return confirm('Move shop to selected owner? This will change which tenant owns this shop.')"
                                }
                            }
                        }
                    }
                }
            }

            post("/admin/shops/reassign") {
                // Platform admin only — not available to impersonated owner sessions
                val params = call.receiveParameters()
                val shopId = params["shopId"]?.toIntOrNull()
                val newOwnerId = params["newOwnerId"]?.toIntOrNull()
                if (shopId != null && newOwnerId != null) {
                    val ok = db.reassignShopToOwner(shopId, newOwnerId)
                    println("[WebAdmin] Shop $shopId reassigned → owner $newOwnerId (ok=$ok)")
                }
                call.respondRedirect("/shops/edit?id=$shopId")
            }

            post("/shops/app-login") {
                val params = call.receiveParameters()
                val sid = params["id"]?.toIntOrNull()
                val u = params["app_username"]?.trim().orEmpty()
                val p = params["app_password"].orEmpty()
                if (sid != null && u.isNotBlank() && p.isNotBlank()) db.setShopAppAccount(sid, u, p)
                call.respondRedirect("/shops/edit?id=$sid")
            }

            post("/shops/app-login/remove") {
                val params = call.receiveParameters()
                val sid = params["id"]?.toIntOrNull()
                if (sid != null) db.removeShopAppAccount(sid)
                call.respondRedirect("/shops/edit?id=$sid")
            }

            post("/shops/force-logout") {
                val params = call.receiveParameters()
                val sid = params["id"]?.toIntOrNull()
                if (sid != null) {
                    db.bumpAppAccountTokenVersion("shop", sid)
                    println("[WebAdmin/ForceLogout] Force-logged out shop $sid")
                }
                call.respondRedirect("/shops/edit?id=$sid")
            }

            // ── GSM telephony handlers (only registered in Asterisk mode) ────
            if (asteriskAdmin != null) {

                post("/shops/telephony/save") {
                    val params = call.receiveParameters()
                    val sid = params["id"]?.toIntOrNull()
                        ?: return@post call.respondRedirect("/shops")
                    val existing = db.getShopTelephonyConfig(sid)
                    db.upsertShopTelephonyConfig(existing.copy(
                        phoneNumber = params["telephony_phone_number"]?.trim()?.takeIf { it.isNotBlank() },
                        carrier = params["telephony_carrier"]?.trim()?.lowercase()?.takeIf { it.isNotBlank() },
                    ))
                    call.respondRedirect("/telephony/shop?id=$sid&tmsg=${java.net.URLEncoder.encode("✅ Number & carrier saved.", Charsets.UTF_8)}")
                }

                // Lebara balance: text "balance" to 5010; the reply arrives async as an inbound SMS.
                post("/shops/telephony/balance") {
                    val params = call.receiveParameters()
                    val sid = params["id"]?.toIntOrNull()
                        ?: return@post call.respondRedirect("/telephony/setup")
                    val r = telephony.LebaraTopup.requestBalance(telephonyService, sid)
                    val msg = if (r.success) "✅ Balance requested — Lebara replies by SMS in a few seconds. Reload to see it."
                        else "⚠️ Balance request failed: ${r.errorMessage ?: r.body}"
                    call.respondRedirect("/telephony/shop?id=$sid&tmsg=${java.net.URLEncoder.encode(msg, Charsets.UTF_8)}")
                }

                // Lebara prepaid top-up: send "Topup <8-digit> <6-digit>" to 5010 from the shop's SIM.
                post("/shops/telephony/topup") {
                    val params = call.receiveParameters()
                    val sid = params["id"]?.toIntOrNull()
                        ?: return@post call.respondRedirect("/shops")
                    val result = telephony.LebaraTopup.send(telephonyService, sid, params["code1"], params["code2"])
                    val msg = if (result.success) "✅ Top-up SMS sent to 5010 from this shop's SIM."
                        else "⚠️ Top-up failed: ${result.errorMessage ?: result.body}"
                    call.respondRedirect("/telephony/shop?id=$sid&tmsg=${java.net.URLEncoder.encode(msg, Charsets.UTF_8)}")
                }

                post("/shops/telephony/regenerate-sip") {
                    val params = call.receiveParameters()
                    val sid = params["id"]?.toIntOrNull()
                        ?: return@post call.respondRedirect("/shops")
                    db.upsertShopTelephonyConfig(db.getShopTelephonyConfig(sid).copy(sipPassword = null))
                    val msg = try {
                        asteriskAdmin.provisioner.provisionShop(sid)
                        "✅ New SIP password generated and provisioned."
                    } catch (e: Exception) {
                        "⚠️ Password cleared, but provisioning failed: ${e.message}"
                    }
                    call.respondRedirect("/telephony/shop?id=$sid&tmsg=${java.net.URLEncoder.encode(msg, Charsets.UTF_8)}")
                }

                post("/shops/telephony/test-sms") {
                    val params = call.receiveParameters()
                    val sid = params["id"]?.toIntOrNull()
                        ?: return@post call.respondRedirect("/shops")
                    val to = params["test_to_phone"]?.trim().orEmpty()
                    val msg = if (to.isBlank()) {
                        "⚠️ Enter a destination number for the test SMS."
                    } else {
                        val from = telephony.resolveShopSenderNumber(db, sid)
                        val result = telephonyService.sendSms(sid, from, to, "Test SMS — shop $sid. Reply with nothing; note the sender number.")
                        if (result.success) "✅ Test SMS sent to $to. Read the sender number on that phone and enter it above."
                        else "⚠️ Test SMS failed: ${result.errorMessage ?: result.body}"
                    }
                    call.respondRedirect("/telephony/shop?id=$sid&tmsg=${java.net.URLEncoder.encode(msg, Charsets.UTF_8)}")
                }

                // Assign a scanned SIM (by IMSI) to a shop, then auto-provision.
                get("/reliability") {
                    val events = db.getReliabilityEvents(200)
                    val fmt = java.time.format.DateTimeFormatter.ofPattern("MMM d  HH:mm:ss")
                        .withZone(java.time.ZoneId.of("Europe/Copenhagen"))
                    call.respondAdminPage(
                        titleText = "Reliability log",
                        subtitle = "Auto-detected modem restarts and call-blocking events (newest first)",
                        activePath = "/reliability",
                    ) {
                        div("panel") {
                            p("hint") {
                                +"Problems the system detected and (where possible) recovered from. Events flagged "
                                +"for the admin also SMS the number set under Telephony setup → Reachability alerts."
                            }
                            if (events.isEmpty()) {
                                p { +"No events recorded yet." }
                            } else {
                                table {
                                    thead { tr { th { +"Time" }; th { +"Severity" }; th { +"Category" }; th { +"Shop" }; th { +"Detail" } } }
                                    tbody {
                                        for (e in events) {
                                            tr {
                                                td { +fmt.format(java.time.Instant.ofEpochMilli(e.createdAt)) }
                                                td {
                                                    +when (e.severity) {
                                                        "error" -> "🔴 error"
                                                        "warn" -> "🟠 warn"
                                                        else -> "🟢 info"
                                                    }
                                                }
                                                td { code { +e.category } }
                                                td { +(e.shopId?.let { db.getShopById(it)?.name ?: "shop $it" } ?: "-") }
                                                td { +e.message }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                post("/telephony/assign") {
                    val params = call.receiveParameters()
                    val imsi = params["imsi"]?.trim().orEmpty()
                    val sid = params["shopId"]?.toIntOrNull()
                    val msg = when {
                        imsi.isBlank() -> "⚠️ Missing IMSI."
                        sid == null || sid <= 0 -> "⚠️ Pick a shop."
                        else -> try {
                            asteriskAdmin.provisioner.assignShopToImsi(sid, imsi)
                            "✅ SIM $imsi assigned and provisioned."
                        } catch (e: asterisk.ModemNotUsableException) {
                            // The SIM binding DID persist — only the trunk write failed. Saying
                            // "assign failed" would send the admin to re-assign a SIM that is
                            // already assigned, instead of to the modem, which is the real problem.
                            "⚠️ SIM $imsi assigned, but NOT provisioned: ${e.message}"
                        } catch (e: Exception) {
                            "⚠️ Assign failed: ${e.message}"
                        }
                    }
                    call.respondRedirect("/telephony/setup?tmsg=${java.net.URLEncoder.encode(msg, Charsets.UTF_8)}")
                }

                post("/telephony/alert-phone") {
                    val phone = call.receiveParameters()["phone"]?.trim().orEmpty()
                    db.setSipAlertAdminPhone(phone.ifBlank { null })
                    val msg = if (phone.isBlank()) "✅ Admin alert number cleared."
                              else "✅ Admin alert number saved: $phone"
                    call.respondRedirect("/telephony/setup?tmsg=${java.net.URLEncoder.encode(msg, Charsets.UTF_8)}")
                }

                // ── Modem firmware update (QFirehose), detached — UNASSIGNED modems only ──
                post("/telephony/modem/firmware-update") {
                    val usbPort = call.receiveParameters()["usbPort"]?.trim().orEmpty()
                    val modem = asteriskAdmin.modemScanner.scan().firstOrNull { it.usbPort == usbPort }
                    val msg = when {
                        usbPort.isBlank() -> "⚠️ Missing modem port."
                        modem == null -> "⚠️ Modem $usbPort not found — rescan."
                        modem.assignedShopId != null ->
                            "⚠️ Modem $usbPort is assigned to ${modem.assignedShopName ?: "a shop"} — unassign it before flashing."
                        else -> {
                            val r = asteriskAdmin.firmwareUpdater.start(usbPort)
                            if (r.ok) return@post call.respondRedirect(
                                "/telephony/modem/firmware-status?port=${java.net.URLEncoder.encode(usbPort, Charsets.UTF_8)}"
                            )
                            "⚠️ ${r.message}"
                        }
                    }
                    call.respondRedirect("/telephony/setup?tmsg=${java.net.URLEncoder.encode(msg, Charsets.UTF_8)}")
                }

                // Live status + log for a modem firmware flash (auto-refreshes while running).
                get("/telephony/modem/firmware-status") {
                    val port = call.request.queryParameters["port"]?.trim().orEmpty()
                    val st = asteriskAdmin.firmwareUpdater.status(port)
                    call.respondAdminPage("Firmware update — $port", activePath = "/telephony/setup") {
                        div("panel") {
                            if (st.running) {
                                p { b { +"⏳ Flashing $port… do NOT unplug or power off the modem or the server." } }
                                script { unsafe { raw("setTimeout(function(){location.reload()},5000);") } }
                            } else {
                                val flashed = st.log.contains("Upgrade module successfully", ignoreCase = true)
                                if (flashed) {
                                    div {
                                        style = "background:#0f2a18;border-left:4px solid #5CFF9B;padding:12px 16px;border-radius:8px;margin-bottom:12px"
                                        p { b { +"✅ Firmware flash complete for $port." } }
                                        p { +"Now POWER-CYCLE this modem — unplug and replug its USB (or power-cycle the hub). After a soft reset the EC25 stays half-booted, so its version won't read until it re-enumerates." }
                                        p { +"Then rescan: the Firmware column will show the new version." }
                                    }
                                    a(href = "/telephony/setup", classes = "btn primary") { +"↻ Rescan modems" }
                                } else {
                                    div {
                                        style = "background:#33122a;border-left:4px solid #ffcc66;padding:12px 16px;border-radius:8px;margin-bottom:12px"
                                        p { b { +"⚠️ Flash finished but \"Upgrade module successfully\" was NOT found (unit result: ${st.result})." } }
                                        p { +"Do NOT power-cycle yet — check the log below. If it didn't complete, the modem may still be on the old firmware." }
                                    }
                                    a(href = "/telephony/setup", classes = "btn") { +"← Back to telephony" }
                                }
                            }
                            hr {}
                            h3 { +"QFirehose log" }
                            pre {
                                style = "white-space:pre-wrap;max-height:60vh;overflow:auto;background:#0f172a;color:#e2e8f0;padding:12px;border-radius:8px;font-size:12px"
                                +st.log
                            }
                        }
                    }
                }

                // ── Per-shop phone line page: all of one shop's line controls in one place ──
                get("/telephony/shop") {
                    val sid = call.request.queryParameters["id"]?.toIntOrNull()
                        ?: return@get call.respondRedirect("/telephony/setup")
                    val shop = db.getShopById(sid) ?: return@get call.respondRedirect("/telephony/setup")
                    val tele = db.getShopTelephonyConfig(sid)
                    val trunkName = asteriskAdmin.config.trunkName(sid)
                    val trunkState = asteriskAdmin.amiClient.quectelDeviceStates()[trunkName]
                    val tmsg = call.request.queryParameters["tmsg"]
                    call.respondAdminPage("Phone line — ${shop.name}", activePath = "/telephony/setup") {
                        div("panel") {
                            if (!tmsg.isNullOrBlank()) p { b { +tmsg } }
                            p("hint") {
                                +"SIM (IMSI): "
                                if (tele.imsi.isNullOrBlank()) {
                                    em { +"none — assign a modem on the " }
                                    a(href = "/telephony/setup") { +"Telephony page" }
                                } else {
                                    code { +tele.imsi!! }
                                    +"  •  trunk $trunkName: "
                                    +(if (!asteriskAdmin.amiClient.connected) "AMI offline"
                                      else trunkState ?: "not loaded")
                                    +"  •  device ${tele.modemDataDevice ?: "unresolved"}"
                                }
                                +"  •  last provisioned: "
                                +(tele.provisionedAt?.let {
                                    java.time.Instant.ofEpochMilli(it)
                                        .atZone(java.time.ZoneId.of("Europe/Copenhagen"))
                                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                                } ?: "never")
                            }
                            form(action = "/shops/telephony/save", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = sid.toString() }
                                label { +"SIM phone number (E.164)" }
                                p("hint") { +"These SIMs don't report their own number — use \"Send test SMS\" to a phone you can read, then type the number here." }
                                textInput { name = "telephony_phone_number"; value = tele.phoneNumber ?: ""; placeholder = "+4512345678" }
                                +" "
                                label { +"SIM carrier" }
                                select {
                                    name = "telephony_carrier"
                                    option { value = ""; selected = tele.carrier.isNullOrBlank(); +"— none —" }
                                    option { value = "lebara"; selected = tele.carrier == "lebara"; +"Lebara" }
                                }
                                +" "
                                submitInput(classes = "btn primary") { value = "Save number & carrier" }
                            }
                            if (tele.carrier == "lebara" && !tele.imsi.isNullOrBlank()) {
                                form(action = "/shops/telephony/topup", method = FormMethod.post) {
                                    hiddenInput { name = "id"; value = sid.toString() }
                                    label { +"💳 Lebara top-up" }
                                    p("hint") { +"Enter the two voucher codes from the top-up card — sends \"Topup <8-digit> <6-digit>\" to 5010 from this shop's SIM." }
                                    textInput { name = "code1"; placeholder = "8-digit code"; attributes["inputmode"] = "numeric" }
                                    +" "
                                    textInput { name = "code2"; placeholder = "6-digit code"; attributes["inputmode"] = "numeric" }
                                    +" "
                                    submitInput(classes = "btn primary") { value = "Send top-up" }
                                }
                            }
                            if (tele.carrier == "lebara" && !tele.imsi.isNullOrBlank()) {
                                hr {}
                                h3 { +"💰 Balance" }
                                if (!tele.balance.isNullOrBlank()) {
                                    p { b { +tele.balance!! } }
                                    tele.balanceAt?.let {
                                        p("hint") {
                                            +("as of " + java.time.Instant.ofEpochMilli(it)
                                                .atZone(java.time.ZoneId.of("Europe/Copenhagen"))
                                                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))
                                        }
                                    }
                                } else {
                                    p("hint") { +"No balance yet — request one." }
                                }
                                form(action = "/shops/telephony/balance", method = FormMethod.post) {
                                    hiddenInput { name = "id"; value = sid.toString() }
                                    submitInput(classes = "btn") { value = "↻ Refresh balance" }
                                }
                                p("hint") { +"Sends \"balance\" to 5010; Lebara replies by SMS within a few seconds — reload this page to see it." }
                            }
                            p {
                                +"SIP account for the manager app: "
                                b { +asteriskAdmin.config.endpointId(sid) }
                                +" / "
                                if (tele.sipPassword.isNullOrBlank()) em { +"generated on provisioning" } else code { +tele.sipPassword!! }
                            }
                            form(action = "/shops/telephony/regenerate-sip", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = sid.toString() }
                                submitInput(classes = "btn danger") {
                                    value = "Regenerate SIP password"
                                    attributes["onclick"] =
                                        "return confirm('Generate a new SIP password? The manager app must fetch credentials again before it can register.')"
                                }
                            }
                            if (!tele.imsi.isNullOrBlank()) {
                                form(action = "/shops/telephony/test-sms", method = FormMethod.post) {
                                    hiddenInput { name = "id"; value = sid.toString() }
                                    textInput { name = "test_to_phone"; placeholder = "+45xxxxxxxx" }
                                    +" "
                                    submitInput(classes = "btn") { value = "Send test SMS via this shop's SIM" }
                                }
                                hr {}
                                form(action = "/telephony/unassign", method = FormMethod.post) {
                                    hiddenInput { name = "shopId"; value = sid.toString() }
                                    submitInput(classes = "btn danger") {
                                        value = "Unassign SIM"
                                        attributes["onclick"] = "return confirm('Unassign this shop\\'s SIM? The line stops working until a SIM is reassigned.')"
                                    }
                                }
                            }
                            hr {}
                            a(href = "/shops/edit?id=$sid", classes = "btn") { +"← Back to shop" }
                            +" "
                            a(href = "/telephony/setup", classes = "btn") { +"Telephony overview" }
                        }
                    }
                }

                // Unassign a shop's SIM.
                post("/telephony/unassign") {
                    val params = call.receiveParameters()
                    val sid = params["shopId"]?.toIntOrNull()
                    if (sid != null) runCatching { asteriskAdmin.provisioner.unassignShop(sid) }
                    call.respondRedirect("/telephony/setup?tmsg=${java.net.URLEncoder.encode("SIM unassigned.", Charsets.UTF_8)}")
                }

                // Send a test SMS from a specific modem (by USB port) to discover its number.
                post("/telephony/test-sms") {
                    val params = call.receiveParameters()
                    val usbPort = params["usbPort"]?.trim().orEmpty()
                    val to = params["to"]?.trim().orEmpty()
                    val msg = if (usbPort.isBlank() || to.isBlank()) {
                        "⚠️ Need a modem and a destination number."
                    } else {
                        val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            asteriskAdmin.modemScanner.sendTestSms(usbPort, to, "Test SMS from modem $usbPort — note this sender number.")
                        }
                        "Test SMS to $to from modem $usbPort: $r. Read the sender number on that phone."
                    }
                    call.respondRedirect("/telephony/setup?tmsg=${java.net.URLEncoder.encode(msg, Charsets.UTF_8)}")
                }

                // Applies the settings of docs/phone-server-setup.md section 7b to a modem that no trunk holds.
                post("/telephony/modem/prepare") {
                    val usbPort = call.receiveParameters()["usbPort"]?.trim().orEmpty()
                    val msg = if (usbPort.isBlank()) "⚠️ Need a modem." else {
                        val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            asteriskAdmin.modemScanner.prepareModem(usbPort)
                        }
                        "Prepare $usbPort: $r Scan again to see the result."
                    }
                    call.respondRedirect("/telephony/setup?tmsg=${java.net.URLEncoder.encode(msg, Charsets.UTF_8)}")
                }

                // Switches the hub port of one modem off and on. Refuses unless the trunk is Free or down.
                post("/telephony/modem/power-cycle") {
                    val params = call.receiveParameters()
                    val usbPort = params["usbPort"]?.trim().orEmpty()
                    val force = params["force"] == "1"
                    val msg = if (usbPort.isBlank()) "⚠️ Need a modem." else {
                        val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            asteriskAdmin.portCycler.cycle(usbPort, force)
                        }
                        "Power cycle $usbPort: $r"
                    }
                    call.respondRedirect("/telephony/setup?tmsg=${java.net.URLEncoder.encode(msg, Charsets.UTF_8)}")
                }

                // Sends one SMS from a shop's trunk and reports what the backend can prove about the line.
                val lineTestsRunning = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
                post("/telephony/line/test") {
                    val params = call.receiveParameters()
                    val sid = params["shopId"]?.toIntOrNull()
                    val to = params["to"]?.trim().orEmpty()
                    val suffix = to.filter { it.isDigit() }.takeLast(8)
                    val msg = if (sid == null || suffix.length < 6) "⚠️ Need a shop and a destination number." else if (!lineTestsRunning.add(sid)) {
                        "⚠️ A line test for shop $sid is already running."
                    } else try {
                        val startedAt = System.currentTimeMillis()
                        val sent = telephonyService.sendSms(sid, telephony.resolveShopSenderNumber(db, sid), to, "Line test, shop $sid.")
                        var failure: ReliabilityEvent? = null
                        var waited = 0
                        if (sent.success) {
                            // chan_quectel reports a failed send about 15 s after it accepted the message.
                            // Only a failure that names this recipient counts, so another SMS of the shop cannot fail the test.
                            while (failure == null && waited < 45) {
                                kotlinx.coroutines.delay(3_000)
                                waited += 3
                                failure = db.findSmsSendFailure(sid, startedAt, suffix)
                            }
                        }
                        val tele = db.getShopTelephonyConfig(sid)
                        val trunkState = asteriskAdmin.amiClient.quectelDeviceStatesOrNull()?.get(asteriskAdmin.config.trunkName(sid))
                        val result = asterisk.LineTestReport.build(
                            queued = sent.success,
                            queueDetail = sent.errorMessage ?: sent.body,
                            failureReport = failure?.message,
                            trunkState = trunkState,
                            balanceKr = telephony.LebaraBalance.parseKr(tele.balance),
                            balanceAgeHours = tele.balanceAt?.let { (System.currentTimeMillis() - it) / 3_600_000L },
                            waitedSeconds = waited,
                        )
                        "Line test, shop $sid: ${asterisk.LineTestReport.toMessage(result)}"
                    } finally {
                        lineTestsRunning.remove(sid)
                    }
                    call.respondRedirect("/telephony/setup?tmsg=${java.net.URLEncoder.encode(msg, Charsets.UTF_8)}")
                }
            }

            post("/shops/edit") {
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                val name = params["name"] ?: ""
                val address = params["address"] ?: ""
                val directions = params["directions"] ?: ""
                val managerId = params["managerId"]?.toIntOrNull()
                val poolManagerIds = params.getAll("poolManagerIds")?.mapNotNull { it.toIntOrNull() } ?: emptyList()

                if (id != null) {
                    // Capture routing state before the writes so we only reprovision the
                    // dialplan when the pool or the primary manager actually changed.
                    val oldPrimary = db.getShopById(id)?.managerId
                    val oldPool = db.getShopPoolManagerIds(id).toSet()
                    db.updateShop(id, name, address, directions, managerId)
                    db.setShopPool(id, poolManagerIds)
                    val routingChanged = oldPrimary != managerId || oldPool != poolManagerIds.toSet()

                    // Voice config — operator_phone removed; operator comes from manager phone
                    val voice = ShopVoiceConfig(
                        shopId = id,
                        businessName = params["business_name"]?.trim()?.takeIf { it.isNotBlank() },
                        temporaryOperatorClosed = params["temporary_operator_closed"] == "on",
                        temporaryOperatorClosedMessage = params["temporary_operator_closed_message"]?.trim().orEmpty()
                            .ifBlank { ShopVoiceConfig(id).temporaryOperatorClosedMessage },
                        welcomeOpenMessage = params["welcome_open_message"]?.trim().orEmpty().ifBlank { ShopVoiceConfig(id).welcomeOpenMessage },
                        welcomeClosedMessage = params["welcome_closed_message"]?.trim().orEmpty().ifBlank { ShopVoiceConfig(id).welcomeClosedMessage },
                        communicationRetentionDays = params["communication_retention_days"]?.toIntOrNull()?.coerceIn(1, 36500) ?: 5,
                        customerRetentionDays = params["customer_retention_days"]?.toIntOrNull()?.coerceIn(1, 36500) ?: 730,
                        smsPriceListFooter = params["sms_price_list_footer"]?.trim()?.takeIf { it.isNotBlank() },
                        // Preserve the existing value when this form doesn't render the selector.
                        smsTranslateLang = if (params.contains("sms_translate_lang"))
                            params["sms_translate_lang"]?.trim()?.takeIf { it.isNotBlank() }
                        else db.getShopVoiceConfig(id).smsTranslateLang,
                        // An unchecked checkbox posts nothing, so "absent" is ambiguous: it means
                        // either "unticked" or "this form never showed the field". Distinguish via
                        // the hidden marker below, or a form without it would silently clear the flag.
                        rejectWithheldCallers = if (params.contains("reject_withheld_form"))
                            params["reject_withheld_callers"] == "on"
                        else db.getShopVoiceConfig(id).rejectWithheldCallers,
                    )
                    db.upsertShopVoiceConfig(voice)

                    // Re-render this shop's TTS voice prompts from the new texts (best-effort).
                    asteriskAdmin?.let { runCatching { it.provisioner.regenerateShopPrompts(id) } }

                    // Opening hours
                    fun parseMin(s: String?): Int? {
                        if (s.isNullOrBlank()) return null
                        val parts = s.trim().split(":")
                        if (parts.size != 2) return null
                        val h = parts[0].toIntOrNull() ?: return null
                        val m = parts[1].toIntOrNull() ?: return null
                        if (h !in 0..23 || m !in 0..59) return null
                        return h * 60 + m
                    }

                    val rows = (1..7).map { dow ->
                        val closed = params["oh_${dow}_closed"] != null
                        val openMin = parseMin(params["oh_${dow}_open"]) ?: 9 * 60
                        val closeMin = parseMin(params["oh_${dow}_close"]) ?: 17 * 60
                        ShopOpeningHours(
                            shopId = id,
                            dayOfWeek = dow,
                            openMinute = openMin,
                            closeMinute = closeMin,
                            closed = closed,
                        )
                    }
                    db.upsertShopOpeningHours(rows)

                    // Pool/primary-manager change alters intercom + manager-to-manager
                    // routing baked into the dialplan — reprovision routing (best-effort,
                    // no modem rescan). Unrelated edits (name, hours) skip this.
                    if (routingChanged) {
                        asteriskAdmin?.let { adm -> runCatching { adm.provisioner.reprovisionRouting() } }
                    }
                }
                call.respondRedirect("/shops")
            }


            // Employees
            get("/employees") {
                val impOwnerId = call.impersonatedOwnerId()
                val employees = if (impOwnerId != null) db.getEmployeesByOwner(impOwnerId) else db.getAllEmployees()
                val shops = if (impOwnerId != null) db.getShopsByOwner(impOwnerId) else db.getAllShops()
                val services = if (impOwnerId != null) db.getServicesByOwner(impOwnerId) else db.getAllServices()
                val employeeShopMap = employees.associateWith { emp -> db.getShopIdForEmployee(emp.id) }
                val shopsById = shops.associateBy { it.id }
                val employeeServicesMap = employees.associateWith { emp -> db.getServicesForEmployee(emp.id) }

                call.respondAdminPage(
                    titleText = "Employees",
                    subtitle = "Assign employees to a shop and services",
                    activePath = "/employees",
                ) {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"All employees" }
                            table {
                                thead {
                                    tr {
                                        listOf("ID", "Name", "Phone", "Shop", "Services", "Actions").forEach {
                                            th { +it }
                                        }
                                    }
                                }
                                tbody {
                                    for (emp in employees) {
                                        tr {
                                            td { +emp.id.toString() }
                                            td { +emp.name }
                                            td { +(emp.phone ?: "") }

                                            // Shop
                                            td {
                                                val shopId = employeeShopMap[emp]
                                                val shopName = shopId?.let { shopsById[it]?.name } ?: "None"
                                                +shopName
                                            }

                                            // Services
                                            td {
                                                val empServices = employeeServicesMap[emp].orEmpty()
                                                if (empServices.isEmpty()) {
                                                    span("badge") { +"No services" }
                                                } else {
                                                    ul {
                                                        for (srv in empServices.take(4)) {
                                                            li { +"${srv.name} (${srv.price} kr)" }
                                                        }
                                                        if (empServices.size > 4) {
                                                            li { span("badge") { +"+${empServices.size - 4} more" } }
                                                        }
                                                    }
                                                }
                                            }

                                            // Actions
                                            td {
                                                div("actions") {
                                                    a(href = "/employees/edit?id=${emp.id}", classes = "btn") { +"Edit" }
                                                    a(href = "/employees/delete?id=${emp.id}", classes = "btn danger") {
                                                        onClick = "return confirm('Delete employee ${emp.name}?')"
                                                        +"Delete"
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        div("panel") {
                            h3 { +"Add new employee" }
                            form(action = "/employees/add", method = FormMethod.post) {
                                label { +"Full name" }
                                textInput { name = "name"; placeholder = "Full Name" }
                                label { +"Phone (optional)" }
                                textInput { name = "phone"; placeholder = "+45 12 34 56 78" }
                                br()
                                submitInput(classes = "btn primary") { value = "Add employee" }
                            }
                        }
                    }
                }
            }

            post("/employees/add") {
                val params = call.receiveParameters()
                val name = params["name"] ?: ""
                val phone = params["phone"]
                val impOwnerId = call.impersonatedOwnerId()
                if (impOwnerId != null) {
                    db.addEmployeeForOwner(impOwnerId, name, phone)
                } else {
                    db.addEmployee(name, phone)
                }
                call.respondRedirect("/employees")
            }

            get("/employees/delete") {
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                val impOwnerId = call.impersonatedOwnerId()
                if (id != null) {
                    val isOwned = impOwnerId == null || db.getEmployeesByOwner(impOwnerId).any { it.id == id }
                    if (isOwned) db.deleteEmployee(id)
                }
                call.respondRedirect("/employees")
            }

            get("/employees/edit") {
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                if (id == null) {
                    call.respondRedirect("/employees")
                    return@get
                }

                val impOwnerId = call.impersonatedOwnerId()
                if (impOwnerId != null && !db.getEmployeesByOwner(impOwnerId).any { it.id == id }) {
                    call.respondRedirect("/employees")
                    return@get
                }

                val employee = db.getEmployeeById(id)
                if (employee == null) {
                    call.respondRedirect("/employees")
                    return@get
                }

                val shops = if (impOwnerId != null) db.getShopsByOwner(impOwnerId) else db.getAllShops()
                val currentShopId = db.getShopIdForEmployee(id)

                val allServices = if (impOwnerId != null) db.getServicesByOwner(impOwnerId) else db.getAllServices()
                val employeeServices = db.getServicesForEmployee(id).associateBy { it.id }

                call.respondAdminPage(
                    titleText = "Edit employee",
                    subtitle = employee.name,
                    activePath = "/employees",
                ) {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"Details" }
                            form(action = "/employees/edit", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = employee.id.toString() }
                                label { +"Name" }
                                textInput {
                                    name = "name"
                                    value = employee.name
                                }
                                label { +"Phone" }
                                textInput {
                                    name = "phone"
                                    value = employee.phone ?: ""
                                }
                                label { +"Shop" }
                                select {
                                    name = "shopId"
                                    option { value = ""; +"-- No Shop --" }
                                    for (shop in shops) {
                                        option {
                                            value = shop.id.toString()
                                            if (shop.id == currentShopId) selected = true
                                            +shop.name
                                        }
                                    }
                                }
                                br()
                                submitInput(classes = "btn primary") { value = "Save changes" }
                            }
                        }

                        div("panel") {
                            h3 { +"Services" }
                            p("hint") { +"Assign services this employee can perform." }

                            // Assign
                            form(action = "/employees/services/assign", method = FormMethod.post) {
                                hiddenInput { name = "employee_id"; value = employee.id.toString() }
                                label { +"Add service" }
                                select {
                                    name = "service_id"
                                    for (svc in allServices) {
                                        option {
                                            value = svc.id.toString()
                                            +"${svc.name} (${svc.price} kr)"
                                        }
                                    }
                                }
                                br()
                                submitInput(classes = "btn") { value = "Assign" }
                            }

                            hr()
                            if (employeeServices.isEmpty()) {
                                span("badge") { +"No services assigned" }
                            } else {
                                table {
                                    thead {
                                        tr {
                                            th { +"Service" }
                                            th { +"Price" }
                                            th { +"Actions" }
                                        }
                                    }
                                    tbody {
                                        for (svc in employeeServices.values) {
                                            tr {
                                                td { +svc.name }
                                                td { +"${svc.price} kr" }
                                                td {
                                                    div("actions") {
                                                        a(
                                                            href = "/employees/services/unassign?employee_id=${employee.id}&service_id=${svc.id}",
                                                            classes = "btn danger",
                                                        ) { +"Unassign" }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }


            post("/employees/edit") {
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                val name = params["name"] ?: ""
                val phone = params["phone"]
                val shopId = params["shopId"]?.toIntOrNull()
                val impOwnerId = call.impersonatedOwnerId()

                if (id != null) {
                    val isOwned = impOwnerId == null || db.getEmployeesByOwner(impOwnerId).any { it.id == id }
                    if (isOwned) {
                        db.updateEmployee(id, name, phone)
                        val validShopId = if (impOwnerId != null && shopId != null && !db.isShopOwnedBy(shopId, impOwnerId)) null else shopId
                        if (validShopId != null) {
                            db.assignEmployeeToShop(id, validShopId, exclusive = true)
                        } else {
                            db.removeEmployeeFromAllShops(id)
                        }
                    }
                }

                call.respondRedirect("/employees")
            }

            // Service assignment (moved from /assign-services page)
            post("/employees/services/assign") {
                val params = call.receiveParameters()
                val empId = params["employee_id"]?.toIntOrNull()
                val svcId = params["service_id"]?.toIntOrNull()
                if (empId != null && svcId != null) {
                    db.assignServiceToEmployee(empId, svcId)
                }
                call.respondRedirect("/employees/edit?id=$empId")
            }

            get("/employees/services/unassign") {
                val empId = call.request.queryParameters["employee_id"]?.toIntOrNull()
                val svcId = call.request.queryParameters["service_id"]?.toIntOrNull()
                if (empId != null && svcId != null) {
                    db.removeServiceFromEmployee(empId, svcId)
                }
                call.respondRedirect("/employees/edit?id=$empId")
            }

            // Services
            get("/services") {
                val impOwnerId = call.impersonatedOwnerId()
                val services = if (impOwnerId != null) db.getServicesByOwner(impOwnerId) else db.getAllServices()
                call.respondAdminPage(
                    titleText = "Services",
                    subtitle = "Manage service catalog (price + duration)",
                    activePath = "/services",
                ) {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"All services" }
                            table {
                                thead {
                                    tr {
                                        th { +"ID" }
                                        th { +"Name" }
                                        th { +"Price" }
                                        th { +"Duration" }
                                        th { +"Actions" }
                                    }
                                }
                                tbody {
                                    for (service in services) {
                                        tr {
                                            td { +service.id.toString() }
                                            td { +service.name }
                                            td { +"${"%.2f".format(service.price)} kr" }
                                            td { +"${service.duration} min" }
                                            td {
                                                div("actions") {
                                                    a(href = "/services/edit?id=${service.id}", classes = "btn") { +"Edit" }
                                                    a(href = "/services/delete?id=${service.id}", classes = "btn danger") {
                                                        onClick = "return confirm('Delete service ${service.name}?')"
                                                        +"Delete"
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        div("panel") {
                            h3 { +"Add new service" }
                            form(action = "/services/add", method = FormMethod.post) {
                                label { +"Name" }
                                textInput { name = "name"; placeholder = "Service Name" }
                                label { +"Price (kr)" }
                                numberInput {
                                    name = "price"
                                    placeholder = "Price"
                                    step = "0.01"
                                }
                                label { +"Duration (minutes)" }
                                numberInput {
                                    name = "duration"
                                    placeholder = "Duration"
                                    step = "5"
                                }
                                br()
                                submitInput(classes = "btn primary") { value = "Add service" }
                            }
                        }
                    }
                }
            }

            post("/services/add") {
                val params = call.receiveParameters()
                val name = params["name"] ?: ""
                val price = params["price"]?.toDoubleOrNull() ?: 0.0
                val duration = params["duration"]?.toIntOrNull() ?: 0
                val impOwnerId = call.impersonatedOwnerId()
                if (impOwnerId != null) {
                    db.addServiceForOwner(impOwnerId, name, price, duration)
                } else {
                    db.addService(name, price, duration)
                }
                call.respondRedirect("/services")
            }

            get("/services/delete") {
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                val impOwnerId = call.impersonatedOwnerId()
                if (id != null) {
                    val isOwned = impOwnerId == null || db.getServicesByOwner(impOwnerId).any { it.id == id }
                    if (isOwned) db.deleteService(id)
                }
                call.respondRedirect("/services")
            }

            get("/services/edit") {
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                if (id == null) {
                    call.respondRedirect("/services")
                    return@get
                }
                val impOwnerId = call.impersonatedOwnerId()
                if (impOwnerId != null && !db.getServicesByOwner(impOwnerId).any { it.id == id }) {
                    call.respondRedirect("/services")
                    return@get
                }
                val service = db.getServiceById(id)
                if (service == null) {
                    call.respondRedirect("/services")
                    return@get
                }
                call.respondAdminPage(
                    titleText = "Edit service",
                    subtitle = service.name,
                    activePath = "/services",
                ) {
                    div("panel") {
                        form(action = "/services/edit", method = FormMethod.post) {
                            hiddenInput { name = "id"; value = service.id.toString() }
                            label { +"Name" }
                            textInput { name = "name"; value = service.name }
                            label { +"Price (kr)" }
                            numberInput {
                                name = "price"
                                value = "%.2f".format(service.price)
                                step = "0.01"
                            }
                            label { +"Duration (min)" }
                            numberInput {
                                name = "duration"
                                value = "%d".format(service.duration)
                                step = "1"
                            }
                            br()
                            submitInput(classes = "btn primary") { value = "Save changes" }
                        }
                    }
                }
            }

            post("/services/edit") {
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                val name = params["name"] ?: ""
                val price = params["price"]?.toDoubleOrNull() ?: 0.0
                val duration = params["duration"]?.toInt() ?: 0
                val impOwnerId = call.impersonatedOwnerId()
                if (id != null) {
                    val isOwned = impOwnerId == null || db.getServicesByOwner(impOwnerId).any { it.id == id }
                    if (isOwned) db.updateService(id, name, price, duration)
                }
                call.respondRedirect("/services")
            }

            get("/assign-services") {
                val employees = db.getAllEmployees()
                val services = db.getAllServices()
                val assignments = db.getAllEmployeeServiceRelations()

                call.respondAdminPage(
                    titleText = "Assign services",
                    subtitle = "(Deprecated) Use Employees → Edit to manage assignments.",
                    activePath = "/employees",
                ) {
                    div("panel") {
                        p("hint") { +"This page is kept for backward compatibility. Please use Employees → Edit." }
                        div("actions") {
                            a(href = "/employees", classes = "btn primary") { +"Go to Employees" }
                        }
                    }

                    // Still show something useful here for now
                    div("panel") {
                        h3 { +"Quick assign" }
                        form(action = "/assign-services/add", method = FormMethod.post) {
                            label { +"Employee" }
                            select {
                                name = "employeeId"
                                for (emp in employees) {
                                    option { value = emp.id.toString(); +emp.name }
                                }
                            }
                            label { +"Service" }
                            select {
                                name = "serviceId"
                                for (svc in services) {
                                    option { value = svc.id.toString(); +svc.name }
                                }
                            }
                            br()
                            submitInput(classes = "btn") { value = "Assign" }
                        }

                        hr()
                        h3 { +"Current assignments" }
                        val grouped = assignments.groupBy { it.first }
                        if (grouped.isEmpty()) {
                            span("badge") { +"No assignments" }
                        } else {
                            for ((employee, svcs) in grouped) {
                                div("panel") {
                                    h3 { +"${employee.name} (${employee.phone})" }
                                    ul {
                                        for ((_, service) in svcs) {
                                            li {
                                                +"${service.name} (${service.price} kr)"
                                                +" "
                                                a(
                                                    href = "/unassign-service?employee_id=${employee.id}&service_id=${service.id}",
                                                    classes = "btn danger",
                                                ) { +"Unassign" }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            post("/assign-services/add") {
                val params = call.receiveParameters()
                val empId = params["employeeId"]?.toIntOrNull()
                val svcId = params["serviceId"]?.toIntOrNull()
                if (empId != null && svcId != null) {
                    db.assignServiceToEmployee(empId, svcId)
                }
                call.respondRedirect("/assign-services")
            }

            get("/unassign-service") {
                val empId = call.request.queryParameters["employee_id"]?.toIntOrNull()
                val svcId = call.request.queryParameters["service_id"]?.toIntOrNull()
                if (empId != null && svcId != null) {
                    db.removeServiceFromEmployee(empId, svcId)
                }
                call.respondRedirect("/assign-services")
            }

            // Appointments
            // Show all appointments
            get("/appointments") {
                val appointments = db.getAllAppointments()
                val employees = db.getAllEmployees().associateBy { it.id }
                val shops = db.getAllShops().associateBy { it.id }

                call.respondAdminPage(
                    titleText = "Appointments",
                    subtitle = "Read-only overview (bookings are created via public booking flow)",
                    activePath = "/appointments",
                ) {
                    div("panel") {
                        table {
                            thead {
                                tr {
                                    th { +"ID" }
                                    th { +"Employee" }
                                    th { +"Shop" }
                                    th { +"Date/Time" }
                                    th { +"Duration" }
                                    th { +"Price" }
                                    th { +"Services" }
                                }
                            }
                            tbody {
                                for (appt in appointments) {
                                    val services = db.getServicesForAppointment(appt.id)
                                    tr {
                                        td { +"${appt.id}" }
                                        td { +employees[appt.employeeId]?.name.orEmpty() }
                                        td { +shops[appt.shopId]?.name.orEmpty() }
                                        td { +java.time.Instant.ofEpochMilli(appt.dateTime).toString() }
                                        td { +"${appt.duration} min" }
                                        td { +"${"%.2f".format(appt.price)} DKK" }
                                        td {
                                            if (services.isEmpty()) {
                                                span("badge") { +"–" }
                                            } else {
                                                ul {
                                                    services.forEach { s ->
                                                        li { +"${s.name} (${s.price} DKK)" }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Show form to create a new appointment
            get("/appointments/add") {
                call.respondText(
                    """
                    <!DOCTYPE html>
                    <html>
                    <head><title>Book Appointment</title></head>
                    <body>
                    ${BookingUI.getFormHtml(shopId = 1, customerId = 1)}
                    </body>
                    </html>
                    """.trimIndent(),
                    ContentType.Text.Html
                )
            }



            get("/test-booking-link") {
                val shops = db.getAllShops()

                call.respondAdminPage(
                    titleText = "Booking link tools",
                    subtitle = "Generate a booking link (or SMS text) for a phone number",
                    activePath = "/test-booking-link",
                ) {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"Generate booking link" }
                            form(action = "/test-booking-link", method = FormMethod.post) {
                                label { +"Shop" }
                                select {
                                    id = "shopSelect"
                                    name = "shop_id"
                                    required = true
                                    for (s in shops) {
                                        option { value = s.id.toString(); +s.name }
                                    }
                                }
                                label { +"Phone" }
                                textInput {
                                    name = "phone"
                                    required = true
                                    placeholder = "+45 12 34 56 78"
                                }
                                br()
                                submitInput(classes = "btn primary") { value = "Generate link" }
                            }
                        }

                        div("panel") {
                            h3 { +"Generate SMS text" }
                            p("hint") { +"Uses /api/booking/create to generate the message body." }
                            form(action = "/api/booking/create", method = FormMethod.post) {
                                label { +"Shop" }
                                select {
                                    id = "shopSelect2"
                                    name = "shop_id"
                                    required = true
                                    for (s in shops) {
                                        option { value = s.id.toString(); +s.name }
                                    }
                                }
                                label { +"Phone" }
                                textInput {
                                    name = "phone"
                                    required = true
                                    placeholder = "+45 12 34 56 78"
                                }
                                br()
                                submitInput(classes = "btn") { value = "Generate SMS text" }
                            }
                        }
                    }
                }
            }

            post("/test-booking-link") {
                    val params = call.receiveParameters()
                    val shopId = params["shop_id"]?.toIntOrNull()
                    val phone = params["phone"]

                    if (shopId == null || phone == null) {
                        return@post call.respond(HttpStatusCode.BadRequest, "Missing shop_id or phone")
                    }

                    val customerId = db.ensureCustomerByPhone(phone, shopId)
                    val booking_token = db.generateBookingToken( customerId, shopId, phone)

                    val baseUrl = PublicBaseUrl.fromCall(call)
                    val fullUrl = "$baseUrl/api/book?token=$booking_token"

                    call.respondText(
                        """<html><body>Generated link: <a href="$fullUrl">$fullUrl</a></body></html>""",
                        ContentType.Text.Html
                    )
                }

            // ── Customers ──────────────────────────────────────────────────────
            // List page with optional search
            get("/customers") {
                val search = call.request.queryParameters["q"]?.trim()
                val customers = db.getAllCustomers(search)

                call.respondAdminPage(
                    titleText = "Customers",
                    subtitle = "Browse and verify customer records. 'New' = auto-created on first call/booking. Blocking is tenant-wide: there is no per-shop blocking — one block covers every shop's line, and removing it removes it everywhere.",
                    activePath = "/customers",
                ) {
                    div("panel") {
                        // Search bar
                        form(action = "/customers", method = FormMethod.get) {
                            div("actions") {
                                textInput {
                                    name = "q"
                                    value = search ?: ""
                                    placeholder = "Search by name or phone…"
                                    style = "min-width:260px"
                                }
                                submitInput(classes = "btn") { value = "Search" }
                                if (!search.isNullOrBlank()) {
                                    a(href = "/customers", classes = "btn") { +"Clear" }
                                }
                            }
                        }

                        if (customers.isEmpty()) {
                            p("hint") { +"No customers found${if (!search.isNullOrBlank()) " for \"$search\"" else ""}." }
                        } else {
                            p("hint") { +"${customers.size} customer(s)${if (!search.isNullOrBlank()) " matching \"$search\"" else ""}." }
                            table {
                                thead {
                                    tr {
                                        th { +"ID" }
                                        th { +"Name" }
                                        th { +"Phone" }
                                        th { +"CallApp" }
                                        th { +"CRM status" }
                                        th { +"Blacklisted" }
                                        th { +"Bookings" }
                                        th { +"Actions" }
                                    }
                                }
                                tbody {
                                    for (c in customers) {
                                        val bookingCount = db.getAppointmentCountForCustomer(c.id)
                                        val blacklistShops = db.getBlacklistShopsForPhone(c.phone)
                                        tr {
                                            td { +c.id.toString() }
                                            td { +(c.name.takeIf { it.isNotBlank() && it != "NoName" } ?: "—") }
                                            td { +(c.phone.takeIf { it.isNotBlank() } ?: "—") }
                                            td {
                                                if (!c.callappName.isNullOrBlank()) {
                                                    span("badge ok") { +"📇 ${c.callappName}" }
                                                } else {
                                                    span { style = "color:#aaa"; +"—" }
                                                }
                                            }
                                            td {
                                                // "New" = auto-created stub; any other value = manually set CRM label
                                                span("badge ${if (c.status == "New") "warn" else "ok"}") {
                                                    +(c.status.ifBlank { "—" })
                                                }
                                            }
                                            td {
                                                // Blocking is tenant-wide, so the shop names are
                                                // provenance only — listing them read as "blocked
                                                // just there", which was never true.
                                                if (blacklistShops.isEmpty()) {
                                                    span("badge ok") { +"No" }
                                                } else {
                                                    span("badge danger") { +"Blocked — all shops" }
                                                }
                                            }
                                            td { +bookingCount.toString() }
                                            td {
                                                div("actions") {
                                                    a(href = "/customers/edit?id=${c.id}", classes = "btn") { +"Edit" }
                                                    a(href = "/customers/delete?id=${c.id}", classes = "btn danger") {
                                                        onClick = "return confirm('Delete customer ${c.id} (${c.phone})? This cannot be undone.')"
                                                        +"Delete"
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Edit customer: all fields editable + blacklist info + delete
            get("/customers/edit") {
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/customers")
                val customer = db.getCustomerById(id)
                    ?: return@get call.respondRedirect("/customers")
                val bookingCount = db.getAppointmentCountForCustomer(id)
                val recentAppts = db.getAppointmentsForCustomer(id).take(10)
                val blacklistShops = db.getBlacklistShopsForPhone(customer.phone)

                call.respondAdminPage(
                    titleText = "Edit customer",
                    subtitle = "ID ${customer.id} · ${customer.phone}",
                    activePath = "/customers",
                ) {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"Customer details" }
                            form(action = "/customers/edit", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = customer.id.toString() }

                                label { +"Name" }
                                textInput {
                                    name = "name"
                                    value = customer.name.takeIf { it != "NoName" } ?: ""
                                    placeholder = "Customer name"
                                }

                                label { +"Phone (E.164)" }
                                textInput {
                                    name = "phone"
                                    value = customer.phone
                                    placeholder = "+4512345678"
                                }

                                label { +"CRM status" }
                                p("hint") { +"'New' means auto-created from an incoming call or booking. You can change this to any label (e.g. VIP, Regular)." }
                                textInput {
                                    name = "status"
                                    value = customer.status
                                    placeholder = "New"
                                }

                                label { +"Payment method" }
                                select {
                                    name = "payment"
                                    listOf(
                                        "0" to "— Unknown",
                                        "1" to "Cash",
                                        "2" to "Card",
                                        "3" to "MobilePay",
                                        "4" to "PayPal",
                                        "5" to "Revolut",
                                    ).forEach { (v, lbl) ->
                                        option {
                                            value = v
                                            selected = (customer.payment.toString() == v)
                                            +lbl
                                        }
                                    }
                                }

                                label { +"Preferred language" }
                                select {
                                    name = "language"
                                    listOf(
                                        "0" to "— Unknown",
                                        "1" to "English",
                                        "2" to "Danish",
                                    ).forEach { (v, lbl) ->
                                        option {
                                            value = v
                                            selected = (customer.language.toString() == v)
                                            +lbl
                                        }
                                    }
                                }

                                br()
                                submitInput(classes = "btn primary") { value = "Save changes" }
                                +" "
                                a(href = "/customers", classes = "btn") { +"Cancel" }
                            }

                            hr()
                            h3 { +"Blacklist status" }
                            if (blacklistShops.isEmpty()) {
                                p { span("badge ok") { +"Not blocked" } }
                            } else {
                                p { span("badge danger") { +"Blocked on every shop line" } }
                                p("hint") {
                                    +("Blocking is tenant-wide: one block covers all shops, and removing it in the "
                                        + "app's Blacklist page removes it everywhere. Added from: "
                                        + blacklistShops.joinToString(", ") { it.second } + ".")
                                }
                            }

                            // History — the thing that was missing. Before this existed, a lifted
                            // block looked identical to one that had never been made, so "I blocked
                            // them and they still got through" could not be checked at all.
                            val blockHistory = db.getBlacklistHistory(customer.phone, limit = 20)
                            if (blockHistory.isEmpty()) {
                                p("hint") { +"No block/unblock history recorded for this number yet." }
                            } else {
                                table("table") {
                                    thead { tr { th { +"When" }; th { +"Action" }; th { +"By" }; th { +"Reason" } } }
                                    tbody {
                                        for (e in blockHistory) {
                                            tr {
                                                td { +fmtTs(e.at) }
                                                td {
                                                    span("badge ${if (e.action == "block") "danger" else "ok"}") {
                                                        +e.action
                                                    }
                                                }
                                                td { +(e.actor ?: "—") }
                                                td { +(e.reason ?: "—") }
                                            }
                                        }
                                    }
                                }
                            }

                            // ── Call recording — ADMIN ONLY ───────────────────
                            // The whole web backend already requires an AdminSession (the global
                            // intercept), so this page is admin-only by construction. The check is
                            // repeated here anyway so the control cannot leak if the gate above
                            // ever changes, and so the intent is visible at the point of use.
                            if (call.sessions.get<AdminSession>() != null) {
                                val recRule = db.getActiveCallRecordingRule(customer.phone)
                                val recordings = db.listCallRecordingsForPhone(customer.phone)

                                hr()
                                h3 { +"🔴 Call recording" }
                                form(action = "/recordings/toggle", method = FormMethod.post) {
                                    hiddenInput { name = "id"; value = customer.id.toString() }
                                    label {
                                        checkBoxInput {
                                            name = "enabled"
                                            checked = recRule != null
                                            onChange = "this.form.reason.required = this.checked"
                                        }
                                        +" Record calls with ${customer.phone}"
                                    }
                                    br()
                                    label { +"Reason (required to turn on — kept on the record)" }
                                    textInput {
                                        name = "reason"
                                        value = recRule?.reason ?: ""
                                        placeholder = "e.g. threatening staff — documenting for police"
                                        if (recRule == null) required = false
                                    }
                                    br()
                                    submitInput(classes = "btn primary") { value = "Save recording setting" }
                                }
                                if (recRule != null) {
                                    p {
                                        span("badge warn") { +"Recording" }
                                        +" since ${fmtTs(recRule.createdAt)}"
                                        recRule.expiresAt?.let { +" · expires ${fmtTs(it)}" }
                                    }
                                    p("hint") {
                                        +("Both inbound and outbound calls with this number are "
                                          + "recorded, with no announcement. Expires unless renewed; "
                                          + "un-tick to stop immediately.")
                                    }
                                } else {
                                    p("hint") {
                                        +("Off. Recording applies to this customer's registered "
                                          + "number exactly as shown above — if the modem reports a "
                                          + "different format, correct the phone field first.")
                                    }
                                }

                                h4 { +"Recordings (${recordings.size})" }
                                if (recordings.isEmpty()) {
                                    p("hint") { +"None yet." }
                                } else {
                                    table {
                                        thead { tr { th { +"When" }; th { +"Dir" }; th { +"Audio" }; th { +"" }; th { +"" } } }
                                        tbody {
                                            for (rec in recordings) {
                                                val f = java.io.File(rec.path)
                                                // A 44-byte file is a bare WAV header: the call was never answered, so
                                                // there are no audio samples in it.
                                                val haveAudio = asterisk.CallRecordingReaper.hasAudio(f)
                                                tr {
                                                    td { +fmtTs(rec.startedAt) }
                                                    td { +rec.direction }
                                                    td {
                                                        if (haveAudio) +"${f.length() / 1024} kB"
                                                        else span("badge") { +"no audio — not answered" }
                                                    }
                                                    td {
                                                        if (haveAudio) {
                                                            // Plays in place. Still goes through
                                                            // the one guarded streaming route — the
                                                            // element only points at it.
                                                            //
                                                            // preload="none" matters: with metadata
                                                            // or auto, merely opening this page
                                                            // would fetch every recording and write
                                                            // a "play" entry for each, which would
                                                            // make the chain of custody worthless.
                                                            // The request now happens only when the
                                                            // admin presses play.
                                                            audio {
                                                                attributes["controls"] = "controls"
                                                                attributes["preload"] = "none"
                                                                attributes["src"] = "/recordings/audio?id=${rec.id}"
                                                                attributes["style"] = "height:32px;max-width:240px"
                                                            }
                                                        }
                                                    }
                                                    td {
                                                        form(action = "/recordings/preserve", method = FormMethod.post) {
                                                            hiddenInput { name = "id"; value = rec.id.toString() }
                                                            hiddenInput { name = "on"; value = if (rec.preserved) "0" else "1" }
                                                            hiddenInput { name = "back"; value = "/customers/edit?id=${customer.id}" }
                                                            submitInput(classes = "btn") {
                                                                value = if (rec.preserved) "Release" else "Keep"
                                                            }
                                                        }
                                                        form(action = "/recordings/delete", method = FormMethod.post) {
                                                            hiddenInput { name = "id"; value = rec.id.toString() }
                                                            hiddenInput { name = "back"; value = "/customers/edit?id=${customer.id}" }
                                                            submitInput(classes = "btn danger") {
                                                                value = "Delete"
                                                                onClick = "return confirm('Delete the recording from " +
                                                                    fmtTs(rec.startedAt) + " permanently? " +
                                                                    (if (rec.preserved) "It is marked as evidence. " else "") +
                                                                    "The audio cannot be recovered.')"
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    p("hint") {
                                        +("Kept recordings are never auto-deleted; the rest are "
                                          + "removed after ${asterisk.CallRecordingReaper.RECORDING_RETENTION_DAYS} days. "
                                          + "Every playback is logged.")
                                    }
                                }
                            }

                            hr()
                            h3 { +"Danger zone" }
                            form(action = "/customers/delete", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = customer.id.toString() }
                                p("hint") { +"Deletes this customer record. Appointment history is retained for auditing." }
                                submitInput(classes = "btn danger") {
                                    value = "Delete customer"
                                    onClick = "return confirm('Delete customer ${customer.id} (${customer.phone})? This cannot be undone.')"
                                }
                            }
                        }

                        div("panel") {
                            // ── CallApp directory info ─────────────────────────
                            val screening = db.getCustomerCallAppScreening(customer.id)
                            h3 { +"📇 CallApp directory" }
                            if (screening == null) {
                                p("hint") { +"Not yet screened — screening runs in the background every 6 hours." }
                            } else if (!screening.found) {
                                p {
                                    span("badge warn") { +"Not found in directory" }
                                    +" (failures: ${screening.failureCount})"
                                }
                                if (!screening.apiMessage.isNullOrBlank()) {
                                    p("hint") { +"API message: ${screening.apiMessage}" }
                                }
                            } else {
                                p {
                                    span("badge ok") { +"📇 ${screening.name ?: "—"}" }
                                    if (screening.priority != null) {
                                        +" · Priority ${screening.priority}"
                                    }
                                }
                                if (screening.screenedAt > 0) {
                                    val checkedFmt = java.time.Instant.ofEpochMilli(screening.screenedAt)
                                        .atZone(java.time.ZoneId.of("Europe/Copenhagen"))
                                        .format(DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm"))
                                    p("hint") { +"Last checked: $checkedFmt" }
                                }
                            }

                            hr()
                            div("actions") {
                                a(href = "/customers/comms?id=${customer.id}", classes = "btn") {
                                    +"📨 Communication history (SMS + calls)"
                                }
                            }
                            hr()
                            h3 { +"Appointment history ($bookingCount total)" }
                            if (recentAppts.isEmpty()) {
                                p("hint") { +"No bookings found." }
                            } else {
                                table {
                                    thead {
                                        tr {
                                            th { +"Date" }
                                            th { +"Shop" }
                                            th { +"Services" }
                                            th { +"Price" }
                                        }
                                    }
                                    tbody {
                                        val shops = db.getAllShops().associateBy { it.id }
                                        for (appt in recentAppts) {
                                            val dt = java.time.Instant.ofEpochMilli(appt.dateTime)
                                                .atZone(java.time.ZoneId.of("Europe/Copenhagen"))
                                                .format(DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm"))
                                            tr {
                                                td { +dt }
                                                td { +(shops[appt.shopId]?.name ?: "#${appt.shopId}") }
                                                td {
                                                    if (appt.services.isEmpty()) {
                                                        span("badge") { +"–" }
                                                    } else {
                                                        +appt.services.joinToString(", ") { it.name }
                                                    }
                                                }
                                                td { +"${"%.2f".format(appt.price)} DKK" }
                                            }
                                        }
                                        if (bookingCount > 10) {
                                            tr {
                                                td {
                                                    colSpan = "4"
                                                    em { +"… and ${bookingCount - 10} more" }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ── Customer communication history page ───────────────────────────
            get("/customers/comms") {
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/customers")
                val customer = db.getCustomerById(id)
                    ?: return@get call.respondRedirect("/customers")

                val smsList   = db.getSmsMessagesForCustomer(customer.id, customer.phone, limit = 200)
                val callsList = db.getVoiceCallsForCustomer(customer.id, customer.phone, limit = 200)
                val shopsMap  = db.getAllShops().associateBy { it.id }

                fun fmtTs(epochMs: Long): String = java.time.Instant.ofEpochMilli(epochMs)
                    .atZone(java.time.ZoneId.of("Europe/Copenhagen"))
                    .format(DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm"))

                call.respondAdminPage(
                    titleText = "Communication history",
                    subtitle = "${customer.name.takeIf { it != "NoName" } ?: "—"} · ${customer.phone}",
                    activePath = "/customers",
                ) {
                    div("panel") {
                        div("actions") {
                            a(href = "/customers/edit?id=$id", classes = "btn") { +"← Back to customer" }
                        }

                        h3 { +"📨 SMS messages (${smsList.size})" }
                        if (smsList.isEmpty()) {
                            p("hint") { +"No SMS messages found." }
                        } else {
                            table {
                                thead {
                                    tr {
                                        th { +"Date" }; th { +"Shop" }; th { +"Dir" }
                                        th { +"From" }; th { +"To" }; th { +"Status" }; th { +"Body" }
                                    }
                                }
                                tbody {
                                    for (m in smsList) {
                                        tr {
                                            td { +fmtTs(m.createdAt) }
                                            td { +(shopsMap[m.shopId]?.name ?: "#${m.shopId}") }
                                            td {
                                                span("badge ${if (m.direction == "inbound") "ok" else ""}") {
                                                    +(if (m.direction == "inbound") "↙ IN" else "↗ OUT")
                                                }
                                            }
                                            td { +m.fromPhone }
                                            td { +m.toPhone }
                                            td { +m.status }
                                            td { style = "max-width:320px;word-break:break-word;"; +m.body }
                                        }
                                    }
                                }
                            }
                        }

                        hr()
                        h3 { +"📞 Call log (${callsList.size})" }
                        if (callsList.isEmpty()) {
                            p("hint") { +"No calls found." }
                        } else {
                            table {
                                thead {
                                    tr {
                                        th { +"Date" }; th { +"Shop" }; th { +"From" }; th { +"To" }
                                        th { +"State" }; th { +"Outcome" }; th { +"Booking" }
                                    }
                                }
                                tbody {
                                    for (c in callsList) {
                                        tr {
                                            td { +fmtTs(c.startedAt) }
                                            td { +(shopsMap[c.shopId]?.name ?: "#${c.shopId}") }
                                            td { +c.fromPhone }
                                            td { +c.toPhone }
                                            td { +c.state }
                                            td { +c.outcome }
                                            td {
                                                if (c.linkedBookingId != null) span("badge ok") { +"#${c.linkedBookingId}" }
                                                else span { style = "color:#aaa"; +"—" }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        hr()
                        h3 { +"⚠️ Danger zone" }
                        p("hint") { +"Permanently deletes communication records for this customer. Active calls are never deleted." }
                        div("actions") {
                            form(action = "/customers/comms/clear-sms", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                submitInput(classes = "btn danger") {
                                    value = "🗑 Clear SMS history (${smsList.size} messages)"
                                    onClick = "return confirm('Delete all ${smsList.size} SMS messages for this customer? This cannot be undone.')"
                                }
                            }
                            +" "
                            form(action = "/customers/comms/clear-calls", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                submitInput(classes = "btn danger") {
                                    value = "🗑 Clear call history (${callsList.size} calls)"
                                    onClick = "return confirm('Delete all ended calls for this customer? Active calls are kept. This cannot be undone.')"
                                }
                            }
                        }
                    }
                }
            }

            post("/customers/comms/clear-sms") {
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                    ?: return@post call.respondRedirect("/customers")
                val customer = db.getCustomerById(id)
                    ?: return@post call.respondRedirect("/customers")
                val deleted = db.clearSmsForCustomer(customer.id, customer.phone)
                println("[Admin] Cleared $deleted SMS messages for customer ${customer.id} (${customer.phone})")
                call.respondRedirect("/customers/comms?id=$id")
            }

            post("/customers/comms/clear-calls") {
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                    ?: return@post call.respondRedirect("/customers")
                val customer = db.getCustomerById(id)
                    ?: return@post call.respondRedirect("/customers")
                val deleted = db.clearCallsForCustomer(customer.id, customer.phone)
                println("[Admin] Cleared $deleted call records for customer ${customer.id} (${customer.phone})")
                call.respondRedirect("/customers/comms?id=$id")
            }

            post("/customers/edit") {
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                    ?: return@post call.respondRedirect("/customers")
                val name    = params["name"]?.trim().orEmpty()
                val phone   = params["phone"]?.trim().orEmpty()
                val status  = params["status"]?.trim().orEmpty().ifBlank { "New" }
                val payment  = params["payment"]?.toIntOrNull() ?: 0
                val language = params["language"]?.toIntOrNull() ?: 0
                db.updateCustomerFull(id, name, phone, status, payment, language)
                call.respondRedirect("/customers")
            }

            // GET confirm-delete (from list "Delete" button with onclick confirm)
            // =================================================================
            // Call recordings — ADMIN ONLY
            //
            // The requirement is that shop managers and owners can never reach this through the
            // web backend. Three independent things have to hold, and relying on any one alone
            // would be thin:
            //
            //  1. The global `intercept` gate already demands an AdminSession for every path that
            //     is not in `isPublic` and does not start with `/owner`. These routes are under
            //     /recordings, so neither applies.
            //  2. Every handler below ALSO checks AdminSession itself and refuses an OwnerSession
            //     explicitly. A future edit to the isPublic list, or a new owner-portal prefix,
            //     cannot silently open these up.
            //  3. Nothing in MobileApi or the JWT surface reads any call_recording table, so the
            //     manager app has no path to them at all. RecordingAccessIsolationTest pins all
            //     three so a later refactor cannot quietly undo it.
            //
            // Refusals answer 404, not 403: whether a given number is being covertly recorded is
            // itself the sensitive fact, and 403 would confirm the page exists.
            // =================================================================

            /**
             * Returns the admin's username, or null (having already answered 404) if the caller is
             * anything else — including a logged-in shop owner.
             */
            suspend fun ApplicationCall.requireAdminForRecordings(): String? {
                val admin = sessions.get<AdminSession>()
                if (admin == null) {
                    val owner = sessions.get<OwnerSession>()
                    println("[Recording] DENIED access to ${request.path()} " +
                            (if (owner != null) "by owner '${owner.ownerName}' (ownerId=${owner.ownerId})"
                             else "by an unauthenticated caller"))
                    respond(HttpStatusCode.NotFound, "Not found")
                    return null
                }
                return admin.username
            }

            get("/recordings") {
                val actor = call.requireAdminForRecordings() ?: return@get
                val rules = db.listCallRecordingRules()
                val recordings = db.listCallRecordings()

                call.respondAdminPage(
                    titleText = "Call recordings",
                    subtitle = "Admin only. Recording is per number and expires unless renewed. " +
                        "Managers and owners cannot reach this page.",
                    activePath = "/recordings",
                ) {
                    div("panel") {
                        h3 { +"Numbers being recorded" }
                        form(action = "/recordings/rules/add", method = FormMethod.post) {
                            div("actions") {
                                textInput { name = "phone"; placeholder = "+45…"; required = true; style = "min-width:160px" }
                                textInput { name = "reason"; placeholder = "Why (required, kept for the record)"; required = true; style = "min-width:320px" }
                                submitInput(classes = "btn") { value = "Start recording" }
                            }
                        }
                        p("hint") {
                            +("The number must match exactly what the modem reports as the caller ID, "
                              + "the same format the blacklist uses. Rules expire after "
                              + "90 days unless renewed.")
                        }
                        if (rules.isEmpty()) {
                            p("hint") { +"No recording rules." }
                        } else {
                            table {
                                thead { tr { th { +"Phone" }; th { +"Reason" }; th { +"Since" }; th { +"Expires" }; th { +"State" }; th { +"" } } }
                                tbody {
                                    for (r in rules) {
                                        tr {
                                            td { +r.phone }
                                            td { +r.reason }
                                            td { +fmtTs(r.createdAt) }
                                            td { +(r.expiresAt?.let { fmtTs(it) } ?: "never") }
                                            td {
                                                if (r.isLive()) span("badge warn") { +"recording" }
                                                else span("badge") { +if (r.active) "expired" else "stopped" }
                                            }
                                            td {
                                                if (r.isLive()) {
                                                    form(action = "/recordings/rules/stop", method = FormMethod.post) {
                                                        hiddenInput { name = "id"; value = r.id.toString() }
                                                        submitInput(classes = "btn") { value = "Stop" }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    div("panel") {
                        h3 { +"Recordings" }
                        if (recordings.isEmpty()) {
                            p("hint") { +"Nothing recorded yet." }
                        } else {
                            table {
                                thead { tr { th { +"When" }; th { +"Phone" }; th { +"Shop" }; th { +"Dir" }; th { +"Audio" }; th { +"Evidence" }; th { +"" } } }
                                tbody {
                                    for (rec in recordings) {
                                        val f = java.io.File(rec.path)
                                        // A 44-byte file is a bare WAV header: the call was never answered, so
                                        // there are no audio samples in it.
                                        val haveAudio = asterisk.CallRecordingReaper.hasAudio(f)
                                        tr {
                                            td { +fmtTs(rec.startedAt) }
                                            td { +rec.phone }
                                            td { +rec.shopId.toString() }
                                            td { +rec.direction }
                                            td {
                                                if (haveAudio) +"${f.length() / 1024} kB"
                                                else span("badge") { +"no audio — call not answered" }
                                            }
                                            td {
                                                if (rec.preserved) span("badge ok") { +"kept as evidence" }
                                                else +"—"
                                            }
                                            td {
                                                if (haveAudio) {
                                                    audio {
                                                        attributes["controls"] = "controls"
                                                        attributes["preload"] = "none"
                                                        attributes["src"] = "/recordings/audio?id=${rec.id}"
                                                        attributes["style"] = "height:32px;max-width:240px"
                                                    }
                                                }
                                                form(action = "/recordings/preserve", method = FormMethod.post) {
                                                    hiddenInput { name = "id"; value = rec.id.toString() }
                                                    hiddenInput { name = "on"; value = if (rec.preserved) "0" else "1" }
                                                    submitInput(classes = "btn") {
                                                        value = if (rec.preserved) "Release" else "Keep as evidence"
                                                    }
                                                }
                                                form(action = "/recordings/delete", method = FormMethod.post) {
                                                    hiddenInput { name = "id"; value = rec.id.toString() }
                                                    submitInput(classes = "btn danger") {
                                                        value = "Delete"
                                                        onClick = "return confirm('Delete this recording permanently? " +
                                                            "The audio cannot be recovered.')"
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            p("hint") {
                                +("\"No audio\" is normal: recording only captures the bridged "
                                  + "conversation, so a call nobody answered has nothing in it. "
                                  + "Recordings are deleted after "
                                  + "${asterisk.CallRecordingReaper.RECORDING_RETENTION_DAYS} days "
                                  + "unless marked as evidence. If the disk runs low, new recordings "
                                  + "stop — existing ones are never deleted to make room.")
                            }
                        }
                    }
                }
            }

            post("/recordings/rules/add") {
                val actor = call.requireAdminForRecordings() ?: return@post
                val params = call.receiveParameters()
                val phone = params["phone"]?.trim().orEmpty()
                val reason = params["reason"]?.trim().orEmpty()
                if (phone.isNotBlank() && reason.isNotBlank()) {
                    db.addCallRecordingRule(phone, reason, actor)
                }
                call.respondRedirect("/recordings")
            }

            post("/recordings/rules/stop") {
                val actor = call.requireAdminForRecordings() ?: return@post
                val id = call.receiveParameters()["id"]?.toIntOrNull()
                if (id != null) db.deactivateCallRecordingRule(id, actor)
                call.respondRedirect("/recordings")
            }

            // Marks a recording as evidence, exempting it from the age-based reaper.
            post("/recordings/preserve") {
                val actor = call.requireAdminForRecordings() ?: return@post
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                if (id != null) {
                    db.setCallRecordingPreserved(id, params["on"] == "1", actor)
                }
                // Return to wherever the button was pressed. Only relative in-app paths, so a
                // crafted `back` cannot bounce the admin to another site.
                val back = params["back"]?.takeIf { it.startsWith("/") && !it.startsWith("//") }
                call.respondRedirect(back ?: "/recordings")
            }

            // The checkbox rendered on the customer page posts here. The ROUTE deliberately lives
            // under /recordings even though the control is shown elsewhere: keeping every
            // recording route under one prefix is what makes "is anything outside here serving
            // recordings?" a one-line check, and RecordingAccessIsolationTest enforces it.
            // Same guard as the rest — this switches covert recording of a real person on and off.
            post("/recordings/toggle") {
                val actor = call.requireAdminForRecordings() ?: return@post
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                    ?: return@post call.respondRedirect("/customers")
                val customer = db.getCustomerById(id)
                    ?: return@post call.respondRedirect("/customers")

                val wantOn = params["enabled"] == "on"
                val reason = params["reason"]?.trim().orEmpty()
                val existing = db.getActiveCallRecordingRule(customer.phone)

                when {
                    wantOn && existing == null -> {
                        // A reason is mandatory to switch it on; without one, do nothing rather
                        // than record someone with no stated purpose.
                        if (reason.isBlank()) {
                            println("[Recording] REFUSED to enable for customer $id: no reason given")
                        } else {
                            db.addCallRecordingRule(customer.phone, reason, actor)
                        }
                    }
                    !wantOn && existing != null -> db.deactivateCallRecordingRule(existing.id, actor)
                    wantOn && existing != null && reason.isNotBlank() && reason != existing.reason -> {
                        // Reason edited while already on: supersede the rule so the change is a
                        // new audited row rather than a silent rewrite of the old one.
                        db.deactivateCallRecordingRule(existing.id, actor)
                        db.addCallRecordingRule(customer.phone, reason, actor)
                    }
                }
                call.respondRedirect("/customers/edit?id=$id")
            }

            // Streams the audio. Never a static route and never a guessable path: the id is looked
            // up in the DB and the resolved file must sit inside the configured recordings
            // directory, so a tampered `path` column cannot be used to read arbitrary files.
            get("/recordings/audio") {
                val actor = call.requireAdminForRecordings() ?: return@get
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respond(HttpStatusCode.NotFound, "Not found")
                val rec = db.getCallRecording(id)
                    ?: return@get call.respond(HttpStatusCode.NotFound, "Not found")

                val file = java.io.File(rec.path).canonicalFile
                val root = java.io.File(asterisk.CallRecordingPaths.directory).canonicalFile
                if (!file.path.startsWith(root.path + java.io.File.separator) || !file.isFile) {
                    println("[Recording] REFUSED to serve id=$id: resolved path is outside " +
                            "${root.path} or missing")
                    return@get call.respond(HttpStatusCode.NotFound, "Not found")
                }

                db.logCallRecordingAccess(id, "play", actor,
                    "phone=${util.maskPhone(rec.phone)} bytes=${file.length()}")
                // `inline` plus an explicit audio/wav: Ktor infers audio/x-wav from the
                // extension, which several browsers download rather than play. MixMonitor writes
                // plain RIFF/PCM 16-bit mono 8 kHz, which every current browser plays natively.
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    "inline; filename=\"recording-$id.wav\"",
                )
                call.response.header(HttpHeaders.ContentType, "audio/wav")
                call.respondFile(file)
            }

            // Deletes one recording on explicit admin instruction. Audited as delete-manual, so
            // the chain of custody tells "aged out" apart from "someone removed this".
            post("/recordings/delete") {
                val actor = call.requireAdminForRecordings() ?: return@post
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                if (id != null) asterisk.CallRecordingReaper.deleteOne(db, id, actor)
                val back = params["back"]?.takeIf { it.startsWith("/") && !it.startsWith("//") }
                call.respondRedirect(back ?: "/recordings")
            }

            // ── Flagged-for-deletion review list ───────────────────────────────
            // The grace window only means something if the flags are actually visible, so this
            // page is the other half of the two-stage retention design.
            get("/customers/flagged") {
                // Same zone + pattern the other admin pages use for timestamps.
                fun fmtDate(ms: Long): String = java.time.Instant.ofEpochMilli(ms)
                    .atZone(java.time.ZoneId.of("Europe/Copenhagen"))
                    .format(DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm"))

                val flagged = db.getCustomersFlaggedForDeletion()
                val windowDays = db.getAllShops()
                    .mapNotNull { runCatching { db.getShopVoiceConfig(it.id).customerRetentionDays }.getOrNull() }
                    .maxOrNull()

                call.respondAdminPage(
                    titleText = "Customers flagged for deletion",
                    subtitle = "Profiles with no call, SMS or booking for " +
                        "${windowDays ?: "?"} days. They are deleted $CUSTOMER_DELETION_GRACE_DAYS days " +
                        "after being flagged. Any activity clears the flag automatically — " +
                        "press Keep to clear it manually and restart the clock.",
                    activePath = "/customers",
                ) {
                    div("panel") {
                        if (flagged.isEmpty()) {
                            p("hint") { +"Nothing is flagged for deletion." }
                        } else {
                            p("hint") { +"${flagged.size} customer(s) flagged. Soonest deletion first." }
                            table {
                                thead {
                                    tr {
                                        th { +"ID" }; th { +"Name" }; th { +"Phone" }
                                        th { +"Last activity" }; th { +"Flagged" }
                                        th { +"Deletes on" }; th { +"Actions" }
                                    }
                                }
                                tbody {
                                    val now = System.currentTimeMillis()
                                    for (f in flagged) {
                                        val deleteAt = f.deleteAfter()
                                        val daysLeft = ((deleteAt - now) / (24L * 60 * 60 * 1000)).toInt()
                                        tr {
                                            td { +f.id.toString() }
                                            td { +(f.name.takeIf { it.isNotBlank() && it != "NoName" } ?: "—") }
                                            td { +(f.phone.takeIf { it.isNotBlank() } ?: "—") }
                                            td { +(f.lastActivityAt?.let { fmtDate(it) } ?: "unknown") }
                                            td { +fmtDate(f.flaggedAt) }
                                            td {
                                                if (daysLeft <= 7) span("badge warn") { +"${fmtDate(deleteAt)} ($daysLeft d)" }
                                                else +"${fmtDate(deleteAt)} ($daysLeft d)"
                                            }
                                            td {
                                                form(action = "/customers/keep", method = FormMethod.post) {
                                                    hiddenInput { name = "id"; value = f.id.toString() }
                                                    submitInput(classes = "btn") { value = "Keep" }
                                                }
                                                a(href = "/customers/edit?id=${f.id}", classes = "btn") { +"View" }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Clear the deletion flag and restart the inactivity clock.
            post("/customers/keep") {
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                    ?: return@post call.respondRedirect("/customers/flagged")
                db.keepCustomer(id)
                call.respondRedirect("/customers/flagged")
            }

            get("/customers/delete") {
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/customers")
                db.deleteCustomer(id)
                call.respondRedirect("/customers")
            }

            // POST delete (from edit page danger zone)
            post("/customers/delete") {
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull()
                    ?: return@post call.respondRedirect("/customers")
                db.deleteCustomer(id)
                call.respondRedirect("/customers")
            }

            // =================================================================
            // Step 5 — Owner web-login portal  (/owner-login, /owner, /owner-logout)
            // =================================================================

            get("/owner-login") {
                call.respondHtml {
                    head {
                        meta { charset = "utf-8" }
                        meta { name = "viewport"; content = "width=device-width, initial-scale=1" }
                        title { +"Owner Login" }
                        link(rel = "stylesheet", href = "/static/admin.css", type = "text/css")
                    }
                    body {
                        div("center") {
                            div("card") {
                                h2 { +"Owner Login" }
                                p("hint") { +"Sign in to manage your shops, staff and services." }
                                form(action = "/owner-login", method = FormMethod.post) {
                                    label { +"Username" }
                                    textInput { name = "username"; autoComplete = false }
                                    label { +"Password" }
                                    passwordInput { name = "password"; autoComplete = false }
                                    br()
                                    submitInput(classes = "btn primary") { value = "Sign in" }
                                }
                            }
                        }
                    }
                }
            }

            post("/owner-login") {
                val params = call.receiveParameters()
                val username = params["username"]?.trim() ?: ""
                val password = params["password"] ?: ""
                val result = db.authenticateOwnerAccount(username, password)
                if (result != null) {
                    val (ownerId, _) = result
                    val owner = db.getOwnerById(ownerId)
                    val ownerName = owner?.name ?: "Owner"
                    call.sessions.set(OwnerSession(ownerId = ownerId, ownerName = ownerName))
                    println("[WebAdmin/owner-login] SUCCESS ownerId=$ownerId name='$ownerName'")
                    call.respondRedirect("/owner")
                } else {
                    println("[WebAdmin/owner-login] FAILED username='$username'")
                    call.respondHtml {
                        head {
                            meta { charset = "utf-8" }
                            meta { name = "viewport"; content = "width=device-width, initial-scale=1" }
                            title { +"Owner Login" }
                            link(rel = "stylesheet", href = "/static/admin.css", type = "text/css")
                        }
                        body {
                            div("center") {
                                div("card") {
                                    h2 { +"Owner Login" }
                                    p("hint") { +"Invalid credentials." }
                                    a(href = "/owner-login", classes = "btn") { +"Try again" }
                                }
                            }
                        }
                    }
                }
            }

            get("/owner-logout") {
                call.sessions.clear<OwnerSession>()
                call.respondRedirect("/owner-login")
            }

            get("/owner") {
                val session = call.sessions.get<OwnerSession>()!!
                val shops = db.getShopsByOwner(session.ownerId)
                val managers = db.getManagersByOwner(session.ownerId)
                val employees = db.getEmployeesByOwner(session.ownerId)
                val services = db.getServicesByOwner(session.ownerId)
                call.respondOwnerPage(session, "Dashboard", "/owner") {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"🏪 Shops (${shops.size})" }
                            if (shops.isEmpty()) {
                                p("hint") { +"No shops yet." }
                            } else {
                                ul {
                                    for (s in shops) { li { +s.name } }
                                }
                            }
                            div("actions") {
                                a(href = "/owner/shops", classes = "btn primary") { +"Manage shops →" }
                            }
                        }
                        div("panel") {
                            h3 { +"👥 Employees (${employees.size})" }
                            if (employees.isEmpty()) {
                                p("hint") { +"No employees yet." }
                            } else {
                                ul {
                                    for (e in employees) { li { +e.name } }
                                }
                            }
                            div("actions") {
                                a(href = "/owner/employees", classes = "btn primary") { +"Manage employees →" }
                            }
                        }
                        div("panel") {
                            h3 { +"🧾 Services (${services.size})" }
                            if (services.isEmpty()) {
                                p("hint") { +"No services yet." }
                            } else {
                                ul {
                                    for (s in services) { li { +"${s.name} — ${"%.0f".format(s.price)} kr / ${s.duration} min" } }
                                }
                            }
                            div("actions") {
                                a(href = "/owner/services", classes = "btn primary") { +"Manage services →" }
                            }
                        }
                        div("panel") {
                            h3 { +"🧑‍💼 Managers (${managers.size})" }
                            if (managers.isEmpty()) {
                                p("hint") { +"No managers yet." }
                            } else {
                                ul {
                                    for (m in managers) { li { +m.name } }
                                }
                            }
                            div("actions") {
                                a(href = "/owner/managers", classes = "btn primary") { +"Manage managers →" }
                            }
                        }
                    }
                }
            }

            // =================================================================
            // Step 9 — Platform-admin owner management  (/admin/owners)
            // Step 6 — Impersonation: /admin/switch-owner/{id}, /admin/exit-owner
            // =================================================================

            get("/admin/owners") {
                val owners = db.getAllOwners()
                val impersonating = call.sessions.get<ImpersonationSession>()
                call.respondAdminPage(
                    titleText = "Owners",
                    subtitle = "Manage SaaS tenants (owners)",
                    activePath = "/admin/owners",
                ) {
                    if (impersonating != null) {
                        div("panel") {
                            p {
                                span("badge warn") { +"Impersonating: ${impersonating.ownerName} (id=${impersonating.ownerId})" }
                                +" "
                                a(href = "/admin/exit-owner", classes = "btn") { +"Exit impersonation" }
                            }
                        }
                    }
                    div("grid-2") {
                        div("panel") {
                            h3 { +"All owners" }
                            table {
                                thead {
                                    tr {
                                        th { +"ID" }; th { +"Name" }; th { +"Slug" }; th { +"Active" }
                                        th { +"Login" }; th { +"Actions" }
                                    }
                                }
                                tbody {
                                    for (owner in owners) {
                                        val account = db.getOwnerAccountByOwnerId(owner.id)
                                        tr {
                                            td { +owner.id.toString() }
                                            td { +owner.name }
                                            td { +(owner.slug ?: "—") }
                                            td { span("badge ${if (owner.active) "ok" else "warn"}") { +(if (owner.active) "Yes" else "No") } }
                                            td {
                                                if (account != null) span("badge ok") { +account.username }
                                                else span("badge warn") { +"No login" }
                                            }
                                            td {
                                                div("actions") {
                                                    a(href = "/admin/owners/edit?id=${owner.id}", classes = "btn") { +"Edit" }
                                                    a(href = "/admin/switch-owner/${owner.id}", classes = "btn") { +"Impersonate" }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        div("panel") {
                            h3 { +"Add owner" }
                            form(action = "/admin/owners/add", method = FormMethod.post) {
                                label { +"Owner name" }
                                textInput { name = "name"; placeholder = "Acme Salons" }
                                label { +"Slug (optional, URL-friendly)" }
                                textInput { name = "slug"; placeholder = "acme-salons" }
                                label { +"Login username" }
                                textInput { name = "username"; placeholder = "acme-admin" }
                                label { +"Password" }
                                passwordInput { name = "password"; placeholder = "Secure password" }
                                br()
                                submitInput(classes = "btn primary") { value = "Create owner" }
                            }
                        }
                    }
                }
            }

            post("/admin/owners/add") {
                val params = call.receiveParameters()
                val name     = params["name"]?.trim().orEmpty()
                val slug     = params["slug"]?.trim()?.takeIf { it.isNotBlank() }
                val username = params["username"]?.trim().orEmpty()
                val password = params["password"].orEmpty()
                if (name.isNotBlank() && username.isNotBlank() && password.isNotBlank()) {
                    val ownerId = db.addOwner(name, slug)
                    if (ownerId > 0) db.addOwnerAccount(ownerId, username, password)
                }
                call.respondRedirect("/admin/owners")
            }

            get("/admin/owners/edit") {
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/admin/owners")
                val owner = db.getOwnerById(id)
                    ?: return@get call.respondRedirect("/admin/owners")
                val account = db.getOwnerAccountByOwnerId(id)
                call.respondAdminPage(
                    titleText = "Edit owner — ${owner.name}",
                    activePath = "/admin/owners",
                ) {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"Owner details" }
                            form(action = "/admin/owners/edit", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                label { +"Name" }
                                textInput { name = "name"; value = owner.name }
                                label { +"Slug" }
                                textInput { name = "slug"; value = owner.slug ?: "" }
                                label { +"Active" }
                                checkBoxInput { name = "active"; checked = owner.active }
                                br()
                                submitInput(classes = "btn primary") { value = "Save" }
                            }
                        }
                        div("panel") {
                            h3 { +"Owner login" }
                            if (account != null) {
                                p { +"Current username: "; b { +account.username } }
                            } else {
                                p { em { +"No login set." } }
                            }
                            form(action = "/admin/owners/set-login", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                label { +"Username" }
                                textInput { name = "username"; value = account?.username ?: "" }
                                label { +"Password (leave blank to keep existing)" }
                                passwordInput { name = "password"; placeholder = "New password" }
                                br()
                                submitInput(classes = "btn primary") { value = "Save login" }
                            }
                        }
                    }
                }
            }

            post("/admin/owners/edit") {
                val params = call.receiveParameters()
                val id     = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/admin/owners")
                val name   = params["name"]?.trim().orEmpty()
                val slug   = params["slug"]?.trim()?.takeIf { it.isNotBlank() }
                val active = params["active"] == "on"
                if (name.isNotBlank()) db.updateOwner(id, name, slug, active)
                call.respondRedirect("/admin/owners")
            }

            post("/admin/owners/set-login") {
                val params = call.receiveParameters()
                val id       = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/admin/owners")
                val username = params["username"]?.trim().orEmpty()
                val password = params["password"].orEmpty()
                val existing = db.getOwnerAccountByOwnerId(id)
                when {
                    existing == null && username.isNotBlank() && password.isNotBlank() ->
                        db.addOwnerAccount(id, username, password)
                    existing != null && username.isNotBlank() -> {
                        db.updateOwnerAccount(existing.id, username)
                        if (password.isNotBlank()) db.updateOwnerAccountPassword(existing.id, password)
                    }
                }
                call.respondRedirect("/admin/owners/edit?id=$id")
            }

            get("/admin/switch-owner/{ownerId}") {
                val ownerId = call.parameters["ownerId"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/admin/owners")
                val owner = db.getOwnerById(ownerId)
                    ?: return@get call.respondRedirect("/admin/owners")
                call.sessions.set(ImpersonationSession(ownerId = owner.id, ownerName = owner.name))
                println("[WebAdmin] Admin impersonating ownerId=${owner.id} name='${owner.name}'")
                call.respondRedirect("/admin/owners")
            }

            get("/admin/exit-owner") {
                call.sessions.clear<ImpersonationSession>()
                call.respondRedirect("/admin/owners")
            }

            // =================================================================
            // Step 13 — Owner-scoped portal CRUD pages  (/owner/...)
            // All routes below require OwnerSession (enforced by the intercept above).
            // =================================================================

            // ── Owner / Shops ────────────────────────────────────────────────
            get("/owner/shops") {
                val session = call.sessions.get<OwnerSession>()!!
                val shops = db.getShopsByOwner(session.ownerId)
                val managers = db.getManagersByOwner(session.ownerId).associateBy { it.id }
                call.respondOwnerPage(session, "Shops", "/owner/shops") {
                    div("panel") {
                        div("actions") {
                            a(href = "/owner/shops/add", classes = "btn primary") { +"Add new shop" }
                        }
                        table {
                            thead { tr { th { +"ID" }; th { +"Name" }; th { +"Address" }; th { +"Manager" }; th { +"Actions" } } }
                            tbody {
                                for (s in shops) {
                                    tr {
                                        td { +s.id.toString() }
                                        td { +s.name }
                                        td { +(s.address ?: "—") }
                                        td { +(managers[s.managerId]?.name ?: "Unassigned") }
                                        td {
                                            div("actions") {
                                                a(href = "/owner/shops/edit?id=${s.id}", classes = "btn") { +"Edit" }
                                                a(href = "/owner/shops/delete?id=${s.id}", classes = "btn danger") {
                                                    onClick = "return confirm('Delete shop?')"
                                                    +"Delete"
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            get("/owner/shops/add") {
                val session = call.sessions.get<OwnerSession>()!!
                val managers = db.getManagersByOwner(session.ownerId)
                call.respondOwnerPage(session, "Add shop", "/owner/shops") {
                    div("panel") {
                        form(action = "/owner/shops/add", method = FormMethod.post) {
                            label { +"Shop name" }; textInput { name = "name"; placeholder = "My Shop" }
                            label { +"Address" }; textInput { name = "address"; placeholder = "Street, City" }
                            label { +"Directions" }; textArea { name = "directions"; placeholder = "Arrival instructions" }
                            label { +"Manager" }
                            select {
                                name = "managerId"
                                option { value = ""; +"Unassigned" }
                                for (m in managers) { option { value = m.id.toString(); +m.name } }
                            }
                            br()
                            submitInput(classes = "btn primary") { value = "Add shop" }
                        }
                    }
                }
            }

            post("/owner/shops/add") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val name = params["name"]?.trim().orEmpty()
                val address = params["address"]?.trim().orEmpty()
                val directions = params["directions"]?.trim().orEmpty()
                val managerId = params["managerId"]?.toIntOrNull()
                if (name.isNotBlank()) {
                    val shopId = db.addShopForOwner(session.ownerId, name, address.ifBlank { null }, directions.ifBlank { null })
                    if (shopId > 0 && managerId != null && db.isManagerOwnedBy(managerId, session.ownerId)) {
                        db.updateShop(shopId, name, address.ifBlank { null }, directions.ifBlank { null }, managerId)
                    }
                }
                call.respondRedirect("/owner/shops")
            }

            get("/owner/shops/edit") {
                val session = call.sessions.get<OwnerSession>()!!
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/owner/shops")
                if (!db.isShopOwnedBy(id, session.ownerId)) return@get call.respondRedirect("/owner/shops")
                val shop = db.getShopById(id) ?: return@get call.respondRedirect("/owner/shops")
                val managers = db.getManagersByOwner(session.ownerId)
                val voiceConfig = db.getShopVoiceConfig(id)
                db.ensureDefaultShopOpeningHours(id)
                val openingHours = db.getShopOpeningHours(id).associateBy { it.dayOfWeek }
                val tele = db.getShopTelephonyConfig(id)
                val tmsg = call.request.queryParameters["tmsg"]
                fun fmtMin(min: Int): String { val h = min / 60; val m = min % 60; return "%02d:%02d".format(h, m) }
                call.respondOwnerPage(session, "Edit shop — ${shop.name}", "/owner/shops") {
                    div("panel") {
                        if (!tmsg.isNullOrBlank()) p { b { +tmsg } }
                        form(action = "/owner/shops/edit", method = FormMethod.post) {
                            hiddenInput { name = "id"; value = id.toString() }
                            label { +"Shop name" }; textInput { name = "name"; value = shop.name }
                            label { +"Address" }; textInput { name = "address"; value = shop.address ?: "" }
                            label { +"Directions" }; textArea { name = "directions"; +(shop.directions ?: "") }
                            label { +"Manager (primary)" }
                            select {
                                name = "managerId"
                                option { value = ""; +"Unassigned" }
                                for (m in managers) { option { value = m.id.toString(); if (m.id == shop.managerId) selected = true; +m.name } }
                            }
                            br(); br()
                            label { +"Call pool (additional managers who can receive this shop's calls):" }
                            p("hint") { +"When on duty, every checked manager (plus the primary) rings for this shop's calls and sees its messages." }
                            run {
                                val pool = db.getShopPoolManagerIds(id).toSet()
                                for (m in managers) {
                                    div {
                                        checkBoxInput {
                                            name = "poolManagerIds"
                                            value = m.id.toString()
                                            checked = m.id in pool
                                        }
                                        +(" " + m.name)
                                    }
                                }
                            }

                            hr()
                            h3 { +"Voice / Welcome message" }
                            label { +"Business name" }
                            textInput { name = "business_name"; value = voiceConfig.businessName ?: ""; placeholder = "My Salon" }
                            br(); br()
                            label { +"Welcome message (OPEN):" }; br()
                            textArea { name = "welcome_open_message"; style = "width:100%;height:80px;"; +voiceConfig.welcomeOpenMessage }
                            br(); br()
                            label { +"Welcome message (CLOSED):" }; br()
                            textArea { name = "welcome_closed_message"; style = "width:100%;height:80px;"; +voiceConfig.welcomeClosedMessage }
                            br(); br()
                            label { +"Price list SMS footer (appended after generated price list):" }; br()
                            p("hint") { +"Leave blank for no footer." }
                            textArea { name = "sms_price_list_footer"; style = "width:100%;height:60px;"; +(voiceConfig.smsPriceListFooter ?: "") }
                            br(); br()
                            label { +"Translate incoming SMS to (staff language):" }; br()
                            p("hint") { +"When set, incoming customer texts are auto-translated into this language for the staff to read. The original is always kept. Requires the translation model to be configured on the server." }
                            select {
                                name = "sms_translate_lang"
                                val current = voiceConfig.smsTranslateLang ?: ""
                                listOf(
                                    "" to "Off (no translation)",
                                    "th" to "Thai",
                                    "da" to "Danish",
                                    "en" to "English",
                                ).forEach { (code, labelText) ->
                                    option {
                                        value = code
                                        if (code == current) selected = true
                                        +labelText
                                    }
                                }
                            }

                            hr()
                            h3 { +"Incoming calls" }
                            hiddenInput { name = "reject_withheld_form"; value = "1" }
                            label {
                                checkBoxInput {
                                    name = "reject_withheld_callers"
                                    checked = voiceConfig.rejectWithheldCallers
                                }
                                +" Reject callers who withhold their number"
                            }
                            p("hint") {
                                +("They are hung up on immediately and never ring the phone. The attempt still "
                                  + "appears in the call log. Off by default — these are usually real customers.")
                            }

                            hr()
                            h3 { +"Data retention" }
                            label { +"Communication history — keep for (days)" }; br()
                            numberInput { name = "communication_retention_days"; value = voiceConfig.communicationRetentionDays.toString(); min = "1"; max = "36500"; step = "1" }
                            p("hint") { +"Default: 5 days." }; br()
                            label { +"Customer profile — flag after (days without activity)" }; br()
                            numberInput { name = "customer_retention_days"; value = voiceConfig.customerRetentionDays.toString(); min = "1"; max = "36500"; step = "1" }
                            p("hint") {
                                +("Default: 730 days (two years). Flagged customers are listed for review and deleted "
                                  + "$CUSTOMER_DELETION_GRACE_DAYS days later; any activity clears the flag.")
                            }; br()
                            a(href = "/customers/flagged") { +"Review customers flagged for deletion →" }

                            hr()
                            h3 { +"Opening hours" }
                            table {
                                fun ohRow(dow: Int, label: String) {
                                    val row = openingHours[dow]
                                    tr {
                                        td { +label }
                                        td { checkBoxInput { name = "oh_${dow}_closed"; if (row?.closed == true) checked = true }; +" Closed" }
                                        td { +"Open: "; textInput { name = "oh_${dow}_open"; value = fmtMin(row?.openMinute ?: (9 * 60)); placeholder = "09:00" } }
                                        td { +"Close: "; textInput { name = "oh_${dow}_close"; value = fmtMin(row?.closeMinute ?: (17 * 60)); placeholder = "17:00" } }
                                    }
                                }
                                ohRow(1, "Mon"); ohRow(2, "Tue"); ohRow(3, "Wed"); ohRow(4, "Thu")
                                ohRow(5, "Fri"); ohRow(6, "Sat"); ohRow(7, "Sun")
                            }

                            br()
                            submitInput(classes = "btn primary") { value = "Save changes" }
                        }

                        hr()
                        h3 { +"📱 Mobile App Login (in-shop use)" }
                        val shopAppUser = db.getShopAppAccountUsername(id)
                        if (shopAppUser != null) { p { +"App username: "; b { +shopAppUser } } }
                        else { p { em { +"No in-shop app login set yet." } } }
                        form(action = "/owner/shops/app-login", method = FormMethod.post) {
                            hiddenInput { name = "id"; value = id.toString() }
                            textInput { name = "app_username"; value = shopAppUser ?: ""; placeholder = "App username" }
                            +" "
                            passwordInput { name = "app_password"; placeholder = "New password (required to change)" }
                            +" "
                            submitInput(classes = "btn primary") { value = "Save App Login" }
                        }
                        if (shopAppUser != null) {
                            form(action = "/owner/shops/app-login/remove", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                submitInput(classes = "btn danger") { value = "Remove App Login" }
                            }
                            form(action = "/owner/shops/force-logout", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                submitInput(classes = "btn danger") {
                                    value = "🚨 Force Logout Phone"
                                    attributes["onclick"] = "return confirm('Force logout the shop phone?')"
                                }
                            }
                        }

                        // Lebara prepaid top-up (owner self-service). Carrier is set by the platform admin.
                        if (tele.carrier == "lebara") {
                            hr()
                            h3 { +"💳 Lebara top-up" }
                            p("hint") { +"Enter the two voucher codes from the top-up card — sends \"Topup <8-digit> <6-digit>\" to 5010 from this shop's SIM." }
                            form(action = "/owner/shops/telephony/topup", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                textInput { name = "code1"; placeholder = "8-digit code"; attributes["inputmode"] = "numeric" }
                                +" "
                                textInput { name = "code2"; placeholder = "6-digit code"; attributes["inputmode"] = "numeric" }
                                +" "
                                submitInput(classes = "btn primary") { value = "Send top-up" }
                            }
                        }
                    }
                }
            }

            post("/owner/shops/telephony/topup") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val sid = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/shops")
                if (!db.isShopOwnedBy(sid, session.ownerId)) return@post call.respondRedirect("/owner/shops")
                val msg = if (db.getShopTelephonyConfig(sid).carrier != telephony.LebaraTopup.CARRIER) {
                    "⚠️ This SIM is not a Lebara line."
                } else {
                    val result = telephony.LebaraTopup.send(telephonyService, sid, params["code1"], params["code2"])
                    if (result.success) "✅ Top-up SMS sent to 5010 from this shop's SIM."
                    else "⚠️ Top-up failed: ${result.errorMessage ?: result.body}"
                }
                call.respondRedirect("/owner/shops/edit?id=$sid&tmsg=${java.net.URLEncoder.encode(msg, Charsets.UTF_8)}")
            }

            post("/owner/shops/app-login") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val sid = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/shops")
                if (!db.isShopOwnedBy(sid, session.ownerId)) return@post call.respondRedirect("/owner/shops")
                val u = params["app_username"]?.trim().orEmpty()
                val p = params["app_password"].orEmpty()
                if (u.isNotBlank() && p.isNotBlank()) db.setShopAppAccount(sid, u, p)
                call.respondRedirect("/owner/shops/edit?id=$sid")
            }

            post("/owner/shops/app-login/remove") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val sid = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/shops")
                if (!db.isShopOwnedBy(sid, session.ownerId)) return@post call.respondRedirect("/owner/shops")
                db.removeShopAppAccount(sid)
                call.respondRedirect("/owner/shops/edit?id=$sid")
            }

            post("/owner/shops/force-logout") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val sid = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/shops")
                if (!db.isShopOwnedBy(sid, session.ownerId)) return@post call.respondRedirect("/owner/shops")
                db.bumpAppAccountTokenVersion("shop", sid)
                call.respondRedirect("/owner/shops/edit?id=$sid")
            }

            post("/owner/shops/edit") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/shops")
                if (!db.isShopOwnedBy(id, session.ownerId)) return@post call.respondRedirect("/owner/shops")
                val name = params["name"]?.trim().orEmpty()
                val address = params["address"]?.trim().orEmpty()
                val directions = params["directions"]?.trim().orEmpty()
                val managerId = params["managerId"]?.toIntOrNull()
                    ?.takeIf { db.isManagerOwnedBy(it, session.ownerId) }
                if (name.isNotBlank()) {
                    val oldPrimary = db.getShopById(id)?.managerId
                    val oldPool = db.getShopPoolManagerIds(id).toSet()
                    db.updateShop(id, name, address.ifBlank { null }, directions.ifBlank { null }, managerId)
                    // Call pool — only managers belonging to this owner may be assigned.
                    val poolManagerIds = (params.getAll("poolManagerIds")?.mapNotNull { it.toIntOrNull() } ?: emptyList())
                        .filter { db.isManagerOwnedBy(it, session.ownerId) }
                    db.setShopPool(id, poolManagerIds)
                    val routingChanged = oldPrimary != managerId || oldPool != poolManagerIds.toSet()
                    val voice = ShopVoiceConfig(
                        shopId = id,
                        businessName = params["business_name"]?.trim()?.takeIf { it.isNotBlank() },
                        temporaryOperatorClosed = false,
                        temporaryOperatorClosedMessage = ShopVoiceConfig(id).temporaryOperatorClosedMessage,
                        welcomeOpenMessage = params["welcome_open_message"]?.trim().orEmpty().ifBlank { ShopVoiceConfig(id).welcomeOpenMessage },
                        welcomeClosedMessage = params["welcome_closed_message"]?.trim().orEmpty().ifBlank { ShopVoiceConfig(id).welcomeClosedMessage },
                        communicationRetentionDays = params["communication_retention_days"]?.toIntOrNull()?.coerceIn(1, 36500) ?: 5,
                        customerRetentionDays = params["customer_retention_days"]?.toIntOrNull()?.coerceIn(1, 36500) ?: 730,
                        smsPriceListFooter = params["sms_price_list_footer"]?.trim()?.takeIf { it.isNotBlank() },
                        smsTranslateLang = if (params.contains("sms_translate_lang"))
                            params["sms_translate_lang"]?.trim()?.takeIf { it.isNotBlank() }
                        else db.getShopVoiceConfig(id).smsTranslateLang,
                        // See the admin handler: the hidden marker distinguishes "unticked" from
                        // "this form never rendered the field", which a bare checkbox cannot.
                        rejectWithheldCallers = if (params.contains("reject_withheld_form"))
                            params["reject_withheld_callers"] == "on"
                        else db.getShopVoiceConfig(id).rejectWithheldCallers,
                    )
                    db.upsertShopVoiceConfig(voice)

                    // Re-render this shop's TTS voice prompts from the new texts (best-effort).
                    asteriskAdmin?.let { adm -> runCatching { voice.shopId.let { adm.provisioner.regenerateShopPrompts(it) } } }

                    fun parseMin(s: String?): Int? {
                        if (s.isNullOrBlank()) return null
                        val parts = s.trim().split(":")
                        if (parts.size != 2) return null
                        val h = parts[0].toIntOrNull() ?: return null
                        val m = parts[1].toIntOrNull() ?: return null
                        if (h !in 0..23 || m !in 0..59) return null
                        return h * 60 + m
                    }
                    val rows = (1..7).map { dow ->
                        ShopOpeningHours(
                            shopId = id, dayOfWeek = dow,
                            openMinute = parseMin(params["oh_${dow}_open"]) ?: 9 * 60,
                            closeMinute = parseMin(params["oh_${dow}_close"]) ?: 17 * 60,
                            closed = params["oh_${dow}_closed"] != null,
                        )
                    }
                    db.upsertShopOpeningHours(rows)

                    // Pool/primary-manager change alters intercom + manager-to-manager
                    // routing baked into the dialplan — reprovision routing (best-effort).
                    if (routingChanged) {
                        asteriskAdmin?.let { adm -> runCatching { adm.provisioner.reprovisionRouting() } }
                    }
                }
                call.respondRedirect("/owner/shops")
            }

            get("/owner/shops/delete") {
                val session = call.sessions.get<OwnerSession>()!!
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/owner/shops")
                if (db.isShopOwnedBy(id, session.ownerId)) {
                    db.deleteShop(id)
                    asteriskAdmin?.let { adm -> runCatching { adm.provisioner.deprovisionShop(id) } }
                }
                call.respondRedirect("/owner/shops")
            }

            // ── Owner / Employees ────────────────────────────────────────────
            get("/owner/employees") {
                val session = call.sessions.get<OwnerSession>()!!
                val employees = db.getEmployeesByOwner(session.ownerId)
                call.respondOwnerPage(session, "Employees", "/owner/employees") {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"All employees" }
                            table {
                                thead { tr { th { +"ID" }; th { +"Name" }; th { +"Phone" }; th { +"Actions" } } }
                                tbody {
                                    for (e in employees) {
                                        tr {
                                            td { +e.id.toString() }; td { +e.name }; td { +(e.phone ?: "—") }
                                            td {
                                                div("actions") {
                                                    a(href = "/owner/employees/edit?id=${e.id}", classes = "btn") { +"Edit" }
                                                    a(href = "/owner/employees/delete?id=${e.id}", classes = "btn danger") {
                                                        onClick = "return confirm('Delete employee?')"
                                                        +"Delete"
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        div("panel") {
                            h3 { +"Add employee" }
                            form(action = "/owner/employees/add", method = FormMethod.post) {
                                label { +"Name" }; textInput { name = "name"; placeholder = "Full name" }
                                label { +"Phone (optional)" }; textInput { name = "phone"; placeholder = "+45 12 34 56 78" }
                                br()
                                submitInput(classes = "btn primary") { value = "Add employee" }
                            }
                        }
                    }
                }
            }

            post("/owner/employees/add") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val name = params["name"]?.trim().orEmpty()
                val phone = params["phone"]?.trim().takeIf { !it.isNullOrBlank() }
                if (name.isNotBlank()) db.addEmployeeForOwner(session.ownerId, name, phone)
                call.respondRedirect("/owner/employees")
            }

            get("/owner/employees/edit") {
                val session = call.sessions.get<OwnerSession>()!!
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/owner/employees")
                val emp = db.getEmployeeById(id) ?: return@get call.respondRedirect("/owner/employees")
                val isOwned = db.isEmployeeOwnedBy(id, session.ownerId)
                if (!isOwned) return@get call.respondRedirect("/owner/employees")
                val shops = db.getShopsByOwner(session.ownerId)
                val currentShopId = db.getShopIdForEmployee(id)
                val allServices = db.getServicesByOwner(session.ownerId)
                val employeeServices = db.getServicesForEmployee(id).associateBy { it.id }
                call.respondOwnerPage(session, "Edit employee — ${emp.name}", "/owner/employees") {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"Details" }
                            form(action = "/owner/employees/edit", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                label { +"Name" }; textInput { name = "name"; value = emp.name }
                                label { +"Phone" }; textInput { name = "phone"; value = emp.phone ?: "" }
                                label { +"Assigned shop" }
                                select {
                                    name = "shopId"
                                    option { value = ""; +"— No shop —" }
                                    for (s in shops) { option { value = s.id.toString(); if (s.id == currentShopId) selected = true; +s.name } }
                                }
                                br()
                                submitInput(classes = "btn primary") { value = "Save" }
                            }
                        }
                        div("panel") {
                            h3 { +"Services" }
                            p("hint") { +"Assign services this employee can perform." }
                            form(action = "/owner/employees/services/assign", method = FormMethod.post) {
                                hiddenInput { name = "employee_id"; value = id.toString() }
                                label { +"Add service" }
                                select {
                                    name = "service_id"
                                    for (svc in allServices) {
                                        if (svc.id !in employeeServices) {
                                            option { value = svc.id.toString(); +"${svc.name} (${"%.0f".format(svc.price)} kr)" }
                                        }
                                    }
                                }
                                br()
                                submitInput(classes = "btn") { value = "Assign service" }
                            }
                            hr()
                            if (employeeServices.isEmpty()) {
                                p("hint") { +"No services assigned yet." }
                            } else {
                                table {
                                    thead { tr { th { +"Service" }; th { +"Price" }; th { +"Duration" }; th { +"Actions" } } }
                                    tbody {
                                        for (svc in employeeServices.values) {
                                            tr {
                                                td { +svc.name }
                                                td { +"${"%.0f".format(svc.price)} kr" }
                                                td { +"${svc.duration} min" }
                                                td {
                                                    a(href = "/owner/employees/services/unassign?employee_id=$id&service_id=${svc.id}", classes = "btn danger") { +"Unassign" }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            post("/owner/employees/services/assign") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val empId = params["employee_id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/employees")
                val svcId = params["service_id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/employees")
                if (db.isEmployeeOwnedBy(empId, session.ownerId) && db.isServiceOwnedBy(svcId, session.ownerId)) {
                    db.assignServiceToEmployee(empId, svcId)
                }
                call.respondRedirect("/owner/employees/edit?id=$empId")
            }

            get("/owner/employees/services/unassign") {
                val session = call.sessions.get<OwnerSession>()!!
                val empId = call.request.queryParameters["employee_id"]?.toIntOrNull() ?: return@get call.respondRedirect("/owner/employees")
                val svcId = call.request.queryParameters["service_id"]?.toIntOrNull() ?: return@get call.respondRedirect("/owner/employees")
                if (db.isEmployeeOwnedBy(empId, session.ownerId) && db.isServiceOwnedBy(svcId, session.ownerId)) {
                    db.removeServiceFromEmployee(empId, svcId)
                }
                call.respondRedirect("/owner/employees/edit?id=$empId")
            }

            post("/owner/employees/edit") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/employees")
                val isOwned = db.getEmployeesByOwner(session.ownerId).any { it.id == id }
                if (!isOwned) return@post call.respondRedirect("/owner/employees")
                val name = params["name"]?.trim().orEmpty()
                val phone = params["phone"]?.trim().takeIf { !it.isNullOrBlank() }
                val shopId = params["shopId"]?.toIntOrNull()
                    ?.takeIf { db.isShopOwnedBy(it, session.ownerId) }
                if (name.isNotBlank()) db.updateEmployee(id, name, phone)
                if (shopId != null) db.assignEmployeeToShop(id, shopId, exclusive = true)
                else db.removeEmployeeFromAllShops(id)
                call.respondRedirect("/owner/employees")
            }

            get("/owner/employees/delete") {
                val session = call.sessions.get<OwnerSession>()!!
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/owner/employees")
                val isOwned = db.getEmployeesByOwner(session.ownerId).any { it.id == id }
                if (isOwned) db.deleteEmployee(id)
                call.respondRedirect("/owner/employees")
            }

            // ── Owner / Services ─────────────────────────────────────────────
            get("/owner/services") {
                val session = call.sessions.get<OwnerSession>()!!
                val services = db.getServicesByOwner(session.ownerId)
                call.respondOwnerPage(session, "Services", "/owner/services") {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"All services" }
                            table {
                                thead { tr { th { +"ID" }; th { +"Name" }; th { +"Price" }; th { +"Duration" }; th { +"Actions" } } }
                                tbody {
                                    for (s in services) {
                                        tr {
                                            td { +s.id.toString() }; td { +s.name }
                                            td { +"${"%.2f".format(s.price)} kr" }; td { +"${s.duration} min" }
                                            td {
                                                div("actions") {
                                                    a(href = "/owner/services/edit?id=${s.id}", classes = "btn") { +"Edit" }
                                                    a(href = "/owner/services/delete?id=${s.id}", classes = "btn danger") {
                                                        onClick = "return confirm('Delete service?')"
                                                        +"Delete"
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        div("panel") {
                            h3 { +"Add service" }
                            form(action = "/owner/services/add", method = FormMethod.post) {
                                label { +"Name" }; textInput { name = "name"; placeholder = "Massage" }
                                label { +"Price (kr)" }; numberInput { name = "price"; step = "0.01"; placeholder = "0.00" }
                                label { +"Duration (min)" }; numberInput { name = "duration"; step = "5"; placeholder = "60" }
                                br()
                                submitInput(classes = "btn primary") { value = "Add service" }
                            }
                        }
                    }
                }
            }

            post("/owner/services/add") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val name = params["name"]?.trim().orEmpty()
                val price = params["price"]?.toDoubleOrNull() ?: 0.0
                val duration = params["duration"]?.toIntOrNull() ?: 0
                if (name.isNotBlank()) db.addServiceForOwner(session.ownerId, name, price, duration)
                call.respondRedirect("/owner/services")
            }

            get("/owner/services/edit") {
                val session = call.sessions.get<OwnerSession>()!!
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/owner/services")
                val svc = db.getServiceById(id) ?: return@get call.respondRedirect("/owner/services")
                val isOwned = db.getServicesByOwner(session.ownerId).any { it.id == id }
                if (!isOwned) return@get call.respondRedirect("/owner/services")
                call.respondOwnerPage(session, "Edit service — ${svc.name}", "/owner/services") {
                    div("panel") {
                        form(action = "/owner/services/edit", method = FormMethod.post) {
                            hiddenInput { name = "id"; value = id.toString() }
                            label { +"Name" }; textInput { name = "name"; value = svc.name }
                            label { +"Price (kr)" }; numberInput { name = "price"; value = "%.2f".format(svc.price); step = "0.01" }
                            label { +"Duration (min)" }; numberInput { name = "duration"; value = "${svc.duration}"; step = "1" }
                            br()
                            submitInput(classes = "btn primary") { value = "Save" }
                        }
                    }
                }
            }

            post("/owner/services/edit") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/services")
                val isOwned = db.getServicesByOwner(session.ownerId).any { it.id == id }
                if (!isOwned) return@post call.respondRedirect("/owner/services")
                val name = params["name"]?.trim().orEmpty()
                val price = params["price"]?.toDoubleOrNull() ?: 0.0
                val duration = params["duration"]?.toIntOrNull() ?: 0
                if (name.isNotBlank()) db.updateService(id, name, price, duration)
                call.respondRedirect("/owner/services")
            }

            get("/owner/services/delete") {
                val session = call.sessions.get<OwnerSession>()!!
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/owner/services")
                val isOwned = db.getServicesByOwner(session.ownerId).any { it.id == id }
                if (isOwned) db.deleteService(id)
                call.respondRedirect("/owner/services")
            }

            // ── Owner / Managers ─────────────────────────────────────────────
            get("/owner/managers") {
                val session = call.sessions.get<OwnerSession>()!!
                val managers = db.getManagersByOwner(session.ownerId)
                call.respondOwnerPage(session, "Managers", "/owner/managers") {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"All managers" }
                            table {
                                thead { tr { th { +"ID" }; th { +"Name" }; th { +"Username" }; th { +"Phone" }; th { +"Actions" } } }
                                tbody {
                                    for (m in managers) {
                                        tr {
                                            td { +m.id.toString() }; td { +m.name }; td { +m.username }; td { +(m.phone ?: "—") }
                                            td {
                                                div("actions") {
                                                    a(href = "/owner/managers/edit?id=${m.id}", classes = "btn") { +"Edit" }
                                                    a(href = "/owner/managers/delete?id=${m.id}", classes = "btn danger") {
                                                        onClick = "return confirm('Delete manager?')"
                                                        +"Delete"
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        div("panel") {
                            h3 { +"Add manager" }
                            form(action = "/owner/managers/add", method = FormMethod.post) {
                                label { +"Name" }; textInput { name = "name"; placeholder = "Jane Doe" }
                                label { +"Username" }; textInput { name = "username"; placeholder = "manager01" }
                                label { +"Password" }; passwordInput { name = "password" }
                                label { +"Phone (optional)" }; textInput { name = "phone"; placeholder = "+45 12 34 56 78" }
                                br()
                                submitInput(classes = "btn primary") { value = "Add manager" }
                            }
                        }
                    }
                }
            }

            post("/owner/managers/add") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val name = params["name"]?.trim().orEmpty()
                val username = params["username"]?.trim().orEmpty()
                val password = params["password"].orEmpty()
                val phone = params["phone"]?.trim().takeIf { !it.isNullOrBlank() }
                if (name.isNotBlank() && username.isNotBlank() && password.isNotBlank()) {
                    db.addManagerForOwner(session.ownerId, name, username, password, phone)
                    asteriskAdmin?.let { adm -> runCatching { adm.provisioner.reprovisionRouting() } }
                }
                call.respondRedirect("/owner/managers")
            }

            get("/owner/managers/edit") {
                val session = call.sessions.get<OwnerSession>()!!
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/owner/managers")
                if (!db.isManagerOwnedBy(id, session.ownerId)) return@get call.respondRedirect("/owner/managers")
                val mgr = db.getManagerById(id) ?: return@get call.respondRedirect("/owner/managers")
                val appUser = db.getManagerAppAccountUsername(id)
                call.respondOwnerPage(session, "Edit manager — ${mgr.name}", "/owner/managers") {
                    div("grid-2") {
                        div("panel") {
                            h3 { +"Details" }
                            form(action = "/owner/managers/edit", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                label { +"Name" }; textInput { name = "name"; value = mgr.name }
                                label { +"Username" }; textInput { name = "username"; value = mgr.username }
                                label { +"Phone" }; textInput { name = "phone"; value = mgr.phone ?: "" }
                                br()
                                label {
                                    checkBoxInput { name = "web_admin_access"; checked = db.getManagerWebAdminAccess(id) }
                                    +" Allow opening the web backend inside the app"
                                }
                                br()
                                label {
                                    checkBoxInput { name = "can_manage_pools"; checked = db.getManagerCanManagePools(id) }
                                    +" Can manage duty and call pools in the app"
                                }
                                br()
                                label {
                                    checkBoxInput { name = "owner_manager"; checked = db.getManagerIsOwnerManager(id) }
                                    +" Owner manager: sees and changes the call pools of every shop of the owner in the app"
                                }
                                br()
                                submitInput(classes = "btn primary") { value = "Save" }
                            }
                            hr()
                            h3 { +"Reset password" }
                            form(action = "/owner/managers/reset-password", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                label { +"New password" }; passwordInput { name = "password"; placeholder = "New password" }
                                br()
                                submitInput(classes = "btn danger") { value = "Reset password" }
                            }
                        }
                        div("panel") {
                            h3 { +"📱 Mobile App Login" }
                            if (appUser != null) { p { +"App username: "; b { +appUser } } }
                            else { p { em { +"No app login set yet." } } }
                            form(action = "/owner/managers/app-login", method = FormMethod.post) {
                                hiddenInput { name = "id"; value = id.toString() }
                                label { +"App username" }
                                textInput { name = "app_username"; value = appUser ?: ""; placeholder = "App username" }
                                label { +"New password" }
                                passwordInput { name = "app_password"; placeholder = "New password (required to change)" }
                                br()
                                submitInput(classes = "btn primary") { value = "Save App Login" }
                            }
                            if (appUser != null) {
                                form(action = "/owner/managers/app-login/remove", method = FormMethod.post) {
                                    hiddenInput { name = "id"; value = id.toString() }
                                    br()
                                    submitInput(classes = "btn danger") { value = "Remove App Login" }
                                }
                                form(action = "/owner/managers/force-logout", method = FormMethod.post) {
                                    hiddenInput { name = "id"; value = id.toString() }
                                    submitInput(classes = "btn danger") {
                                        value = "🚨 Force Logout Phone"
                                        attributes["onclick"] = "return confirm('Force logout the manager phone? Current session revoked immediately.')"
                                    }
                                }
                            }
                        }
                    }
                }
            }

            post("/owner/managers/app-login") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val mid = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/managers")
                if (!db.isManagerOwnedBy(mid, session.ownerId)) return@post call.respondRedirect("/owner/managers")
                val u = params["app_username"]?.trim().orEmpty()
                val p = params["app_password"].orEmpty()
                if (u.isNotBlank() && p.isNotBlank()) db.setManagerAppAccount(mid, u, p)
                call.respondRedirect("/owner/managers/edit?id=$mid")
            }

            post("/owner/managers/app-login/remove") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val mid = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/managers")
                if (!db.isManagerOwnedBy(mid, session.ownerId)) return@post call.respondRedirect("/owner/managers")
                db.removeManagerAppAccount(mid)
                call.respondRedirect("/owner/managers/edit?id=$mid")
            }

            post("/owner/managers/force-logout") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val mid = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/managers")
                if (!db.isManagerOwnedBy(mid, session.ownerId)) return@post call.respondRedirect("/owner/managers")
                db.bumpAppAccountTokenVersion("manager", mid)
                call.respondRedirect("/owner/managers/edit?id=$mid")
            }

            post("/owner/managers/edit") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/managers")
                if (!db.isManagerOwnedBy(id, session.ownerId)) return@post call.respondRedirect("/owner/managers")
                val name = params["name"]?.trim().orEmpty()
                val username = params["username"]?.trim().orEmpty()
                val phone = params["phone"]?.trim().orEmpty()
                if (name.isNotBlank() && username.isNotBlank()) db.updateManager(id, name, phone, username)
                db.setManagerWebAdminAccess(id, params["web_admin_access"] == "on")
                db.setManagerCanManagePools(id, params["can_manage_pools"] == "on")
                db.setManagerIsOwnerManager(id, params["owner_manager"] == "on")
                call.respondRedirect("/owner/managers")
            }

            post("/owner/managers/reset-password") {
                val session = call.sessions.get<OwnerSession>()!!
                val params = call.receiveParameters()
                val id = params["id"]?.toIntOrNull() ?: return@post call.respondRedirect("/owner/managers")
                if (!db.isManagerOwnedBy(id, session.ownerId)) return@post call.respondRedirect("/owner/managers")
                val password = params["password"].orEmpty()
                if (password.isNotBlank()) db.updateManagerPassword(id, password)
                call.respondRedirect("/owner/managers/edit?id=$id")
            }

            get("/owner/managers/delete") {
                val session = call.sessions.get<OwnerSession>()!!
                val id = call.request.queryParameters["id"]?.toIntOrNull()
                    ?: return@get call.respondRedirect("/owner/managers")
                if (db.isManagerOwnedBy(id, session.ownerId)) {
                    db.deleteManager(id)
                    asteriskAdmin?.let { adm -> runCatching { adm.provisioner.removeManager(id) } }
                }
                call.respondRedirect("/owner/managers")
            }

        }
    }

    /** Form field key of a matrix cell: `<managerId>_duty` or `<managerId>_<shopId>`. */
    private fun matrixCellKey(managerId: Int, shopId: Int?): String = "${managerId}_${shopId ?: "duty"}"

    /**
     * Reads the matrix form. Each editable cell has a hidden `o_<key>` with the value as loaded
     * and a checkbox `c_<key>`. Only cells whose checkbox differs from the loaded value become
     * changes, so a value changed elsewhere after the page was loaded is left alone.
     */
    private fun parseMatrixChanges(params: Parameters): List<CallPoolChange> =
        params.names().filter { it.startsWith("o_") }.mapNotNull { name ->
            val key = name.removePrefix("o_")
            val parts = key.split("_")
            val managerId = parts.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
            val shopId = when (val s = parts.getOrNull(1)) {
                "duty" -> null
                else -> s?.toIntOrNull() ?: return@mapNotNull null
            }
            val loaded = params[name] == "1"
            val now = params["c_$key"] == "on"
            if (loaded == now) null else CallPoolChange(managerId, shopId, now)
        }

    /** Renders `/managers/matrix`: one row per manager, an On duty column, then one column per shop. */
    private suspend fun respondCallPoolMatrix(call: ApplicationCall, message: String? = null, error: String? = null) {
        val view = callPoolMatrix.load(call.impersonatedOwnerId())
        val onDuty = view.managers.associate { it.id to it.onDuty }
        call.respondAdminPage(
            titleText = "Duty and call pools",
            subtitle = "Who is on duty, and which shops' calls each manager receives",
            activePath = "/managers/matrix",
        ) {
            message?.let { div("panel") { style = "background:#e6f4ea;color:#137333;"; +it } }
            error?.let { div("panel") { style = "background:#fce8e6;color:#b3261e;font-weight:600;"; +it } }
            div("panel") {
                p("hint") {
                    +"A ticked shop cell puts the manager in that shop's call pool. Only managers on duty are rung. "
                    +"A cell marked \"primary\" is the shop's primary manager; change it on the shop page. "
                    +"A cell marked \"other owner\" pairs a manager and a shop of different owners and cannot be ticked. "
                    +"Only the cells you change are saved."
                }
                form(action = "/managers/matrix", method = FormMethod.post) {
                    div {
                        style = "overflow-x:auto;"
                        table {
                            thead {
                                tr {
                                    th { +"Manager" }
                                    th { style = "text-align:center;"; +"On duty" }
                                    for (shop in view.shops) {
                                        th {
                                            style = "text-align:center;"
                                            +shop.name
                                            if (!shop.hasLine) {
                                                br()
                                                span { style = "color:#5f6368;font-size:11px;font-weight:normal;"; +"no line" }
                                            }
                                        }
                                    }
                                }
                            }
                            tbody {
                                for (m in view.managers) {
                                    tr {
                                        td { +m.name }
                                        td {
                                            style = "text-align:center;"
                                            val key = matrixCellKey(m.id, null)
                                            hiddenInput { name = "o_$key"; value = if (m.onDuty) "1" else "0" }
                                            checkBoxInput { name = "c_$key"; checked = m.onDuty }
                                        }
                                        for (shop in view.shops) {
                                            td {
                                                style = "text-align:center;"
                                                if (shop.id in m.primaryShopIds) {
                                                    checkBoxInput { checked = true; disabled = true }
                                                    div { style = "color:#5f6368;font-size:11px;"; +"primary" }
                                                } else if (!m.canJoin(shop) && shop.id !in m.poolShopIds) {
                                                    checkBoxInput { disabled = true }
                                                    div { style = "color:#5f6368;font-size:11px;"; +"other owner" }
                                                } else {
                                                    val key = matrixCellKey(m.id, shop.id)
                                                    val inPool = shop.id in m.poolShopIds
                                                    hiddenInput { name = "o_$key"; value = if (inPool) "1" else "0" }
                                                    checkBoxInput { name = "c_$key"; checked = inPool }
                                                }
                                            }
                                        }
                                    }
                                }
                                if (view.managers.isEmpty()) tr { td { colSpan = "${view.shops.size + 2}"; +"No managers." } }
                                tr {
                                    td { b { +"On duty per shop" } }
                                    td {}
                                    for (shop in view.shops) {
                                        val covering = view.managers.filter { shop.id in it.poolShopIds || shop.id in it.primaryShopIds }
                                        val count = covering.count { onDuty[it.id] == true }
                                        td {
                                            style = "text-align:center;"
                                            if (covering.isNotEmpty() && count == 0) {
                                                span { style = "color:#b3261e;font-weight:600;"; +"0" }
                                            } else {
                                                +"$count"
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    br()
                    submitInput(classes = "btn primary") { value = "Save" }
                }
            }
        }
    }

    /**
     * Sets one manager on or off duty. A manager with no duty row counts as on duty, so this is
     * also how a never-seen manager is taken out of rotation. Routing reads duty per call, so no
     * reprovisioning is needed.
     *
     * While an owner is impersonated, the manager must belong to that owner.
     */
    private suspend fun changeDuty(call: ApplicationCall) {
        val params = call.receiveParameters()
        val managerId = params["managerId"]?.toIntOrNull()
        val onDuty = params["onDuty"]?.lowercase()?.let { it == "true" || it == "on" || it == "1" }
        if (managerId == null || onDuty == null) {
            call.respond(
                HttpStatusCode.BadRequest,
                "managerId (numeric) and onDuty (true/false) are required.",
            )
            return
        }
        val manager = db.getManagerById(managerId)
        if (manager == null) {
            call.respond(HttpStatusCode.NotFound, "No manager with id $managerId.")
            return
        }
        val impOwnerId = call.impersonatedOwnerId()
        if (impOwnerId != null && !db.isManagerOwnedBy(managerId, impOwnerId)) {
            call.respond(HttpStatusCode.Forbidden, "Manager $managerId belongs to another owner.")
            return
        }

        db.setManagerDuty(managerId, onDuty)
        val state = if (db.isManagerOnDuty(managerId)) "on duty" else "off duty"
        call.respond(HttpStatusCode.OK, "Manager $managerId (${manager.name}) is now $state.")
    }

    /**
     * Adds or removes one manager in one shop's call pool, then reprovisions routing so the
     * dialplan matches the database. Responds in plain text: the caller is a script or a form,
     * not a page.
     *
     * While an owner is impersonated, both the shop and the manager must belong to that owner.
     */
    private suspend fun changePool(call: ApplicationCall, add: Boolean) {
        val params = call.receiveParameters()
        val shopId = params["shopId"]?.toIntOrNull()
        val managerId = params["managerId"]?.toIntOrNull()
        if (shopId == null || managerId == null) {
            call.respond(HttpStatusCode.BadRequest, "shopId and managerId are required and must be numeric.")
            return
        }
        val shop = db.getShopById(shopId)
        val manager = db.getManagerById(managerId)
        if (shop == null) {
            call.respond(HttpStatusCode.NotFound, "No shop with id $shopId.")
            return
        }
        if (manager == null) {
            call.respond(HttpStatusCode.NotFound, "No manager with id $managerId.")
            return
        }
        val impOwnerId = call.impersonatedOwnerId()
        if (impOwnerId != null &&
            !(db.isShopOwnedBy(shopId, impOwnerId) && db.isManagerOwnedBy(managerId, impOwnerId))
        ) {
            call.respond(HttpStatusCode.Forbidden, "Shop $shopId or manager $managerId belongs to another owner.")
            return
        }

        if (add) db.addManagerToShopPool(shopId, managerId) else db.removeManagerFromShopPool(shopId, managerId)
        asteriskAdmin?.let { adm -> runCatching { adm.provisioner.reprovisionRouting() } }

        val pool = db.getShopPoolManagerIds(shopId).sorted().joinToString(",")
        val verb = if (add) "added to" else "removed from"
        call.respond(
            HttpStatusCode.OK,
            "Manager $managerId (${manager.name}) $verb the pool of shop $shopId (${shop.name}). " +
                "Pool is now: [$pool]",
        )
    }
}
