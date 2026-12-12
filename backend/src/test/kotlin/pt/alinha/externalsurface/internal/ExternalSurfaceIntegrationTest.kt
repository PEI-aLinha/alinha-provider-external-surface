package pt.alinha.externalsurface.internal

import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.externalsurface.internal.assistant.GetExternalSurfaceFixesTool
import pt.alinha.externalsurface.internal.assistant.GetExternalSurfaceStatusTool
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import org.springframework.web.context.request.RequestContextHolder
import pt.alinha.core.jobs.JobCompleted
import pt.alinha.core.jobs.JobError
import pt.alinha.core.jobs.JobFailed
import pt.alinha.core.jobs.JobResult
import pt.alinha.core.jobs.JobStatus
import pt.alinha.core.tenant.TenantContext
import pt.alinha.externalsurface.api.ExternalSurfaceApi
import pt.alinha.externalsurface.api.RemediationGuide
import pt.alinha.pluginapi.EvidenceCollected
import pt.alinha.pluginapi.EvidenceOutcome
import pt.alinha.pluginapi.EvidenceStrength
import pt.alinha.pluginapi.EvidenceWithdrawn
import pt.alinha.pluginapi.TenantId
import java.time.Instant
import java.util.UUID

private const val BASE = "/api/external-surface"
private const val DOMAIN = "acme.pt"

@SpringBootTest(classes = [ExternalSurfaceTestApplication::class])
@AutoConfigureMockMvc
@RecordApplicationEvents
class ExternalSurfaceIntegrationTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) = ExternalSurfaceDatabase.register(registry)
    }

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var catalogues: pt.alinha.core.compliance.CatalogueRegistry
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var jobs: FakeJobDispatcher
    @Autowired private lateinit var results: FakeJobResults
    @Autowired private lateinit var organization: FakeOrganizationApi
    @Autowired private lateinit var listener: SurfaceResultListener
    @Autowired private lateinit var scheduler: SurfaceScheduler
    @Autowired private lateinit var api: ExternalSurfaceApi
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var events: ApplicationEvents
    @Autowired private lateinit var statusTool: GetExternalSurfaceStatusTool
    @Autowired private lateinit var fixesTool: GetExternalSurfaceFixesTool

    private lateinit var tenant: String

    @BeforeEach
    fun newTenant() {
        tenant = UUID.randomUUID().toString()
        organization.domains[tenantId()] = DOMAIN
    }

    // -- state and activation -----------------------------------------------------------------------------------

    @Test
    fun `before activation the page sees the profile's domain and nothing running`() {
        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect {
            status { isOk() }
            jsonPath("$.domain") { value(DOMAIN) }
            jsonPath("$.active") { value(false) }
            jsonPath("$.status") { value(null) }
            jsonPath("$.hosts.length()") { value(0) }
        }
        call("responsible") { mvc.get("$BASE/evidence") { it() } }.andExpect { jsonPath("$.length()") { value(0) } }
    }

    @Test
    fun `activating needs the authorization, starts a check and schedules the daily one`() {
        activate(authorized = false).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("AUTHORIZATION_REQUIRED") }
            jsonPath("$.errors[0].field") { value("authorized") }
        }
        assertThat(myJobs()).isEmpty()

        activate().andExpect {
            status { isAccepted() }
            jsonPath("$.active") { value(true) }
            jsonPath("$.status") { value("PENDING") }
        }

        val job = lastJob()
        assertThat(job.request.type).isEqualTo("evidence.collect")
        assertThat(job.request.requestedBy).isEqualTo("external-surface")
        assertThat(job.request.payload).isEqualTo(
            mapOf(
                "provider" to "external-surface",
                "connectionRef" to "providers/external-surface",
                "scope" to mapOf("domain" to DOMAIN, "hosts" to emptyList<String>()),
            ),
        )
        assertThat(audit("external-surface.activated")).singleElement().asString()
            .contains("\"authorized\": true").contains(DOMAIN)
        assertThat(scheduleCount()).isOne()
    }

    @Test
    fun `activating twice starts nothing new`() {
        activate()
        activate().andExpect { status { isOk() } }
        assertThat(myJobs()).hasSize(1)
        assertThat(audit("external-surface.activated")).hasSize(1)
    }

    @Test
    fun `without a domain in the profile nothing can be activated or checked`() {
        organization.domains.remove(tenantId())

        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect { jsonPath("$.domain") { value(null) } }
        activate().andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("DOMAIN_MISSING") }
        }
        assertThat(myJobs()).isEmpty()
    }

    @Test
    fun `only the responsible person may activate, the consultant may manage, the analyst nothing`() {
        activate(role = "analyst").andExpect { status { isForbidden() } }
        activate(role = "consultant").andExpect { status { isForbidden() } }
        hosts("loja.acme.pt", role = "analyst").andExpect { status { isForbidden() } }
        hosts("loja.acme.pt", role = "consultant").andExpect { status { isOk() } }
        activate().andExpect { status { isAccepted() } }
        call("analyst") { mvc.post("$BASE/collections") { it() } }.andExpect { status { isForbidden() } }
        call("consultant") { mvc.get("$BASE/monitoring") { it() } }.andExpect { jsonPath("$.active") { value(true) } }
    }

    @Test
    fun `a role without the plugin's permissions sees nothing`() {
        call("registrant") { mvc.get("$BASE/monitoring") { it() } }.andExpect { status { isForbidden() } }
    }

    /** PRODUCT.md: the analyst sees only the tasks assigned to them, and the external surface is none (alinha#223). */
    @Test
    fun `an analyst sees neither the monitoring nor its results`() {
        activate().andExpect { status { isAccepted() } }

        call("analyst") { mvc.get("$BASE/monitoring") { it() } }.andExpect { status { isForbidden() } }
        call("analyst") { mvc.get("$BASE/evidence") { it() } }.andExpect { status { isForbidden() } }
    }

    @Test
    fun `deactivating stops the schedule and keeps the results`() {
        activate()
        complete(lastJob().id, result())

        call("consultant") { mvc.delete("$BASE/monitoring") { it() } }.andExpect { status { isNoContent() } }

        assertThat(scheduleCount()).isZero()
        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect { jsonPath("$.active") { value(false) } }
        call("responsible") { mvc.get("$BASE/evidence") { it() } }.andExpect { jsonPath("$.length()") { value(3) } }
        assertThat(audit("external-surface.deactivated")).hasSize(1)
        call("responsible") { mvc.delete("$BASE/monitoring") { it() } }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_ACTIVE") }
        }
    }

    @Test
    fun `deactivating abandons a running check, whose late result is neither stored nor announced`() {
        activate()
        val abandoned = lastJob().id

        call("responsible") { mvc.delete("$BASE/monitoring") { it() } }.andExpect { status { isNoContent() } }
        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect { jsonPath("$.status") { value(null) } }
        assertThat(audit("external-surface.deactivated")).singleElement().asString().contains(abandoned.toString())

        complete(abandoned, result())
        assertThat(countEvidence()).isZero()
        assertThat(announcedFor(tenant)).isEmpty()

        // Active again right away: the abandoned check counts for the cooldown, and its result is still ignored.
        activate().andExpect {
            status { isOk() }
            jsonPath("$.status") { value(null) }
        }
        assertThat(myJobs()).hasSize(1)
        complete(abandoned, result())
        assertThat(countEvidence()).isZero()
        assertThat(announcedFor(tenant)).isEmpty()
    }

    @Test
    fun `a failure that arrives after deactivating changes nothing`() {
        activate()
        val abandoned = lastJob().id
        call("responsible") { mvc.delete("$BASE/monitoring") { it() } }.andExpect { status { isNoContent() } }

        fail(abandoned, "domain_not_found")

        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect {
            jsonPath("$.status") { value(null) }
            jsonPath("$.lastError") { value(null) }
        }
        assertThat(audit("external-surface.collection-failed")).isEmpty()
    }

    @Test
    fun `turning the checks off and on again waits for the check now cooldown`() {
        activate()
        complete(lastJob().id, result())
        call("responsible") { mvc.delete("$BASE/monitoring") { it() } }.andExpect { status { isNoContent() } }

        activate().andExpect {
            status { isOk() }
            jsonPath("$.active") { value(true) }
            jsonPath("$.status") { value("ACTIVE") }
        }
        assertThat(myJobs()).hasSize(1)
        assertThat(nextRunAt()).isBetween(Instant.now().plusSeconds(8 * 60), Instant.now().plusSeconds(11 * 60))

        makeDue()
        outsideRequest { scheduler.runDue() }
        assertThat(myJobs()).hasSize(2)
    }

    // -- extra hosts --------------------------------------------------------------------------------------------

    @Test
    fun `extra hosts are normalised, kept inside the domain and sent with the next check`() {
        hosts("https://Loja.Acme.pt/", "www.acme.pt", "portal.acme.pt", "loja.acme.pt").andExpect {
            status { isOk() }
            jsonPath("$.hosts[0].hostname") { value("loja.acme.pt") }
            jsonPath("$.hosts[1].hostname") { value("portal.acme.pt") }
            jsonPath("$.hosts.length()") { value(2) }
            jsonPath("$.hosts[0].inScope") { value(true) }
        }
        assertThat(audit("external-surface.hosts-changed")).singleElement().asString().contains("loja.acme.pt")

        activate()

        assertThat(lastJob().request.payload["scope"]).isEqualTo(
            mapOf("domain" to DOMAIN, "hosts" to listOf("loja.acme.pt", "portal.acme.pt")),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["10.0.0.1", "acme.pt", "notacme.pt", "evil.example", "acme.pt.evil.example", "a b.acme.pt"])
    fun `a host outside the domain, or not a host, is refused on its field`(host: String) {
        hosts("loja.acme.pt", host).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.errors[0].field") { value("hosts[1]") }
        }
    }

    @Test
    fun `a body without hosts is refused and keeps the saved hosts`() {
        hosts("loja.acme.pt")
        call("responsible") { auth ->
            mvc.put("$BASE/hosts") {
                auth()
                contentType = MediaType.APPLICATION_JSON
                content = "{}"
            }
        }.andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.errors[0].field") { value("hosts") }
        }
        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect {
            jsonPath("$.hosts[0].hostname") { value("loja.acme.pt") }
        }
        hosts().andExpect { jsonPath("$.hosts.length()") { value(0) } } // an explicit empty list still clears them
    }

    @Test
    fun `at most ten extra hosts`() {
        hosts(*Array(11) { "h$it.acme.pt" }).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.errors[0].field") { value("hosts") }
        }
    }

    @Test
    fun `when the profile's domain changes, the old hosts are kept but not checked`() {
        hosts("loja.acme.pt")
        organization.domains[tenantId()] = "acme.com"

        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect {
            jsonPath("$.hosts[0].inScope") { value(false) }
        }
        activate()
        assertThat(lastJob().request.payload["scope"]).isEqualTo(mapOf("domain" to "acme.com", "hosts" to emptyList<String>()))
    }

    @Test
    fun `when the profile's domain changes after activation, the checks pause until the new one is authorized`() {
        activate()
        complete(lastJob().id, result())
        val checked = myJobs().size
        organization.domains[tenantId()] = "acme.com"

        call("consultant") { mvc.get("$BASE/monitoring") { it() } }.andExpect {
            jsonPath("$.domain") { value("acme.com") }
            jsonPath("$.active") { value(true) }
            jsonPath("$.status") { value("FAILED") }
            jsonPath("$.lastError") { value("domain_changed") }
        }
        call("consultant") { mvc.post("$BASE/collections") { it() } }.andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DOMAIN_CHANGED") }
        }
        makeDue()
        outsideRequest { scheduler.runDue() }
        makeDue()
        outsideRequest { scheduler.runDue() }
        assertThat(myJobs()).hasSize(checked)
        assertThat(audit("external-surface.collection-failed")).singleElement().asString().contains("domain_changed")

        // Only the Designated Officer's new declaration resumes them, for the new domain.
        activate("consultant").andExpect { status { isForbidden() } }
        activate().andExpect { status { isAccepted() } }
        assertThat(lastJob().request.payload["scope"]).isEqualTo(mapOf("domain" to "acme.com", "hosts" to emptyList<String>()))
        assertThat(audit("external-surface.activated")).hasSize(2).anySatisfy {
            assertThat(it).contains("\"domain\": \"acme.com\"", "\"previousDomain\": \"$DOMAIN\"")
        }
    }

    // -- results ------------------------------------------------------------------------------------------------

    @Test
    fun `a completed check stores the results and announces only what is evidence for a control`() {
        activate()

        complete(lastJob().id, result())

        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect {
            jsonPath("$.status") { value("ACTIVE") }
            jsonPath("$.lastCollectedAt") { exists() }
        }
        call("responsible") { mvc.get("$BASE/evidence") { it() } }.andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(3) }
            jsonPath("$[0].host") { value(DOMAIN) }
            jsonPath("$[0].check") { value("dnssec") }
            jsonPath("$[0].informational") { value(true) }
            jsonPath("$[0].controlIds[0]") { value("PR.SP-1-B") }
            jsonPath("$[1].check") { value("spf") }
            jsonPath("$[1].details.policy") { value("fail") }
            jsonPath("$[2].host") { value("www.acme.pt") }
            jsonPath("$[2].check") { value("tls_certificate") }
            jsonPath("$[2].outcome") { value("FAIL") }
            jsonPath("$[2].strength") { value("TECHNICALLY_VERIFIED") }
        }
        val announced = announcedFor(tenant)
        assertThat(announced).hasSize(3)
        assertThat(announced.map { it.outcome })
            .containsExactlyInAnyOrder(EvidenceOutcome.SATISFIED, EvidenceOutcome.SATISFIED, EvidenceOutcome.NOT_SATISFIED)
        assertThat(announced).allSatisfy { assertThat(it.provider).isEqualTo("external-surface") }
        val certificate = announced.single { it.outcome == EvidenceOutcome.NOT_SATISFIED }
        val read = tenants.runAs(TenantId(UUID.fromString(tenant))) { api.evidence(certificate.evidenceId) }
        assertThat(read?.check).isEqualTo("tls_certificate")
        // NIS2/QNRCS and essential practices: the provider reads the evidence maps of every offered framework.
        assertThat(read?.controlIds).containsExactlyInAnyOrder("PR.SD-2-B", "EP.WEB-1")
        assertThat(certificate.controlIds).containsExactlyInAnyOrder("PR.SD-2-B", "EP.WEB-1")
        assertThat(audit("external-surface.evidence-collected")).singleElement().asString()
            .contains("\"pass\": 2").contains("\"fail\": 1")
    }

    @Test
    fun `a control with a host that could not be checked is not announced as satisfied, only its failures`() {
        activate()

        complete(lastJob().id, partialResult())

        // tls_certificate of www could not be checked: PR.SD-2-B cannot be said to be satisfied.
        assertThat(announcedFor(tenant).map { it.outcome to it.controlIds }).containsExactlyInAnyOrder(
            EvidenceOutcome.SATISFIED to setOf("PR.SP-1-B", "EP.EML-1"),
            EvidenceOutcome.NOT_SATISFIED to setOf("PR.SD-2-B", "PR.SP-1-B", "EP.WEB-1"),
        )
        assertThat(countEvidence()).isEqualTo(4)
    }

    @ParameterizedTest
    @CsvSource(
        // check, reason, byDesign, whether spf's pass still says PR.SP-1-B is satisfied
        "dkim, no_known_selector, true, true",
        "dkim, dns_unavailable, , false",
        // An older worker says nothing about design.
        "dkim, no_known_selector, , false",
        "dmarc, not_zone_apex, true, true",
        "dmarc, dns_unavailable, , false",
        "dmarc, timeout, , false",
        "dmarc, check_error, , false",
    )
    fun `only an unknown that is by design lets the other checks of a control say satisfied`(
        unknown: String, reason: String, byDesign: Boolean?, satisfied: Boolean,
    ) {
        activate()
        val details = buildMap<String, Any> {
            put("reason", reason)
            byDesign?.let { put("byDesign", it) }
        }

        complete(
            lastJob().id,
            result() + mapOf(
                "domainChecks" to listOf(
                    mapOf("check" to "spf", "outcome" to "PASS", "details" to emptyMap<String, Any>()),
                    mapOf("check" to unknown, "outcome" to "UNKNOWN", "details" to details),
                ),
                "hosts" to emptyList<Any>(),
            ),
        )

        assertThat(announcedFor(tenant).map { it.controlIds })
            .isEqualTo(if (satisfied) listOf(setOf("PR.SP-1-B", "EP.EML-1")) else emptyList<Set<String>>())
    }

    @Test
    fun `an essential practices control gets the evidence too, not only NIS2`() {
        activate()

        complete(lastJob().id, result())

        val announced = announcedFor(tenant)
        assertThat(announced.flatMap { it.controlIds }).contains("EP.WEB-1", "EP.EML-1")
        assertThat(mappingVersions()).containsOnly(catalogues.evidenceMappingVersion()).isNotEmpty()
    }

    @ParameterizedTest
    @CsvSource("caa", "dnssec")
    fun `a failed recommendation is stored and shown but never announced, so it cannot become a gap`(check: String) {
        activate()

        complete(
            lastJob().id,
            result() + mapOf(
                "domainChecks" to listOf(
                    mapOf("check" to "spf", "outcome" to "PASS", "details" to emptyMap<String, Any>()),
                    mapOf("check" to check, "outcome" to "FAIL", "details" to emptyMap<String, Any>()),
                ),
                "hosts" to emptyList<Any>(),
            ),
        )

        call("responsible") { mvc.get("$BASE/evidence") { it() } }.andExpect {
            jsonPath("$.length()") { value(2) }
        }
        assertThat(countEvidence()).isEqualTo(2)
        assertThat(announcedFor(tenant).map { it.outcome }).containsExactly(EvidenceOutcome.SATISFIED)
    }

    @ParameterizedTest
    @CsvSource("caa", "dnssec")
    fun `a recommendation that could not be checked does not stop the control from being satisfied`(check: String) {
        activate()

        complete(
            lastJob().id,
            result() + mapOf(
                "domainChecks" to listOf(
                    mapOf("check" to "spf", "outcome" to "PASS", "details" to emptyMap<String, Any>()),
                    mapOf("check" to check, "outcome" to "UNKNOWN", "details" to mapOf("reason" to "dns_unavailable")),
                ),
                "hosts" to emptyList<Any>(),
            ),
        )

        assertThat(announcedFor(tenant).map { it.controlIds }).containsExactly(setOf("PR.SP-1-B", "EP.EML-1"))
    }

    @Test
    fun `a truncated check announces failures only`() {
        activate()

        complete(lastJob().id, result() + ("truncated" to true))

        assertThat(announcedFor(tenant).map { it.outcome }).containsExactly(EvidenceOutcome.NOT_SATISFIED)
    }

    @Test
    fun `deactivating withdraws the evidence`() {
        activate()
        complete(lastJob().id, result())
        assertThat(withdrawals()).isEmpty()

        call("consultant") { mvc.delete("$BASE/monitoring") { it() } }.andExpect { status { isNoContent() } }

        assertThat(withdrawals().single().provider).isEqualTo("external-surface")
    }

    @Test
    fun `authorizing a new domain withdraws the old domain's evidence`() {
        activate()
        complete(lastJob().id, result())
        organization.domains[tenantId()] = "acme.com"

        activate().andExpect { status { isAccepted() } }

        assertThat(withdrawals()).hasSize(1)
    }

    @Test
    fun `a replayed result changes nothing`() {
        activate()
        val job = lastJob().id
        complete(job, result())
        complete(job, result())

        assertThat(countEvidence()).isEqualTo(3)
        // spf and dnssec passed, tls_certificate failed.
        assertThat(announcedFor(tenant)).hasSize(3)
    }

    @Test
    fun `a result about another domain or host is refused as a whole`() {
        activate()
        complete(lastJob().id, result(domain = "evil.example"))

        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect {
            jsonPath("$.status") { value("FAILED") }
            jsonPath("$.lastError") { value("invalid_result") }
        }
        assertThat(countEvidence()).isZero()
    }

    @Test
    fun `another tenant sees nothing and cannot apply this tenant's job`() {
        activate()
        val job = lastJob().id
        val mine = tenant

        newTenant()
        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect { jsonPath("$.active") { value(false) } }
        complete(job, result())
        assertThat(countEvidence()).isZero()
        call("consultant") { mvc.get("$BASE/monitoring") { header("X-Alinha-Tenant", mine); it() } }
            .andExpect { status { isForbidden() } }
    }

    @Test
    fun `another tenant cannot read this tenant's evidence by its id`() {
        activate()
        complete(lastJob().id, result())
        val evidenceId = announcedFor(tenant).first().evidenceId
        assertThat(tenants.runAs(tenantId()) { api.evidence(evidenceId) }).isNotNull()

        newTenant()
        assertThat(tenants.runAs(tenantId()) { api.evidence(evidenceId) }).isNull()
    }

    @Test
    fun `another plugin's job is ignored`() {
        activate()
        val job = lastJob().id
        put(job, result())
        outsideRequest { listener.on(completed(job, requestedBy = "code-repository")) }

        assertThat(countEvidence()).isZero()
    }

    @Test
    fun `a failed job keeps the worker's code, or a generic one when it is not a plain code`() {
        activate()
        fail(lastJob().id, "domain_not_found")
        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect { jsonPath("$.lastError") { value("domain_not_found") } }

        jdbc.update("update externalsurface.surface set collecting_since = now() - interval '1 hour' where tenant_id = ?::uuid", tenant)
        call("responsible") { mvc.post("$BASE/collections") { it() } }.andExpect { status { isAccepted() } }
        fail(lastJob().id, "Not A Code <script>")
        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect { jsonPath("$.lastError") { value("collector_error") } }
    }

    @Test
    fun `a result that cannot be applied marks the check failed instead of leaving it pending`() {
        activate()
        val job = lastJob().id
        results.broken += job
        try {
            complete(job, result())
        } finally {
            results.broken -= job
        }

        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect {
            jsonPath("$.status") { value("FAILED") }
            jsonPath("$.lastError") { value("collector_error") }
        }
        assertThat(countEvidence()).isZero()
    }

    // -- check now and the schedule -----------------------------------------------------------------------------

    @Test
    fun `check now refuses while one runs and right after the last one`() {
        call("responsible") { mvc.post("$BASE/collections") { it() } }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_ACTIVE") }
        }
        activate()
        call("responsible") { mvc.post("$BASE/collections") { it() } }.andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("COLLECTION_RUNNING") }
        }
        complete(lastJob().id, result())
        call("responsible") { mvc.post("$BASE/collections") { it() } }.andExpect {
            status { isTooManyRequests() }
            jsonPath("$.code") { value("TOO_SOON") }
            header { exists("Retry-After") }
        }
    }

    @Test
    fun `the daily check of an active tenant is continuously verified`() {
        activate()
        complete(lastJob().id, result())
        makeDue()

        outsideRequest { scheduler.runDue() }

        assertThat(audit("external-surface.collection-scheduled")).hasSize(1)
        assertThat(nextRunAt()).isAfter(Instant.now().plusSeconds(23 * 3600))
        complete(lastJob().id, result())
        assertThat(strengths().last()).isEqualTo(EvidenceStrength.CONTINUOUSLY_VERIFIED)
    }

    @Test
    fun `a daily check after a long gap is only technically verified`() {
        activate()
        complete(lastJob().id, result())
        jdbc.update("update externalsurface.surface set last_collected_at = now() - interval '3 days' where tenant_id = ?::uuid", tenant)
        makeDue()

        outsideRequest { scheduler.runDue() }
        complete(lastJob().id, result())

        assertThat(strengths().last()).isEqualTo(EvidenceStrength.TECHNICALLY_VERIFIED)
    }

    @Test
    fun `the schedule tries again soon when a check is running`() {
        activate()
        val running = lastJob()
        makeDue()

        outsideRequest { scheduler.runDue() }

        assertThat(lastJob()).isEqualTo(running)
        assertThat(nextRunAt()).isBetween(Instant.now().plusSeconds(10 * 60), Instant.now().plusSeconds(20 * 60))
    }

    @Test
    fun `a daily check without a domain fails with a code the page explains`() {
        activate()
        complete(lastJob().id, result())
        organization.domains.remove(tenantId())
        makeDue()

        outsideRequest { scheduler.runDue() }

        call("responsible") { mvc.get("$BASE/monitoring") { it() } }.andExpect { jsonPath("$.lastError") { value("domain_missing") } }
        assertThat(scheduleCount()).isOne()
    }

    @Test
    fun `a schedule left without active checks is forgotten`() {
        val orphan = UUID.randomUUID()
        jdbc.update("insert into externalsurface.collection_schedule (tenant_id, next_run_at) values (?, now() - interval '1 minute')", orphan)

        outsideRequest { scheduler.runDue() }

        assertThat(jdbc.queryForObject("select count(*) from externalsurface.collection_schedule where tenant_id = ?", Int::class.java, orphan)).isZero()
    }

    // -- assistant tool (ADR 0023) ------------------------------------------------------------------------------

    private fun status(
        granted: Array<String> = arrayOf("external-surface:read"),
        callerTenant: TenantId = tenantId(),
        requestTenant: TenantId = tenantId(),
    ): String? = outsideRequest {
        val caller = AssistantCaller(
            callerTenant,
            object : Permissions { override fun has(resource: String, action: String) = "$resource:$action" in granted },
            "someone",
        )
        tenants.runAs(requestTenant) { statusTool.call(caller, emptyMap())?.facts }
    }?.joinToString("\n") { "${it.label}: ${it.value}" }

    @Test
    fun `get_external_surface_status says the checks are not active before activation`() {
        assertThat(status()).contains("Verificações da superfície externa: não ativas")
            .contains("Domínio do perfil: $DOMAIN").doesNotContain("Estado da última verificação")
    }

    @Test
    fun `get_external_surface_status shows state, date, hosts and per-check counts, never details`() {
        activate()
        hosts("shop.$DOMAIN")
        complete(lastJob().id, result())

        val text = status()!!

        assertThat(text).contains("Verificações da superfície externa: ativas")
            .contains("Outros servidores: shop.$DOMAIN")
            .contains("Estado da última verificação: concluída")
            .contains("Última verificação concluída: 20")
            .contains("SPF: 1 em conformidade, 0 em falha, 0 sem resultado")
            .contains("Certificado TLS: 0 em conformidade, 1 em falha, 0 sem resultado")
            .contains("DNSSEC (recomendação): 1 em conformidade")
            .doesNotContain("expired").doesNotContain("policy")
    }

    @Test
    fun `get_external_surface_status shows a failed check's code`() {
        activate()
        fail(lastJob().id, "domain_not_found")

        assertThat(status()).contains("Estado da última verificação: falhou (domain_not_found)")
    }

    @Test
    fun `get_external_surface_status is null without permission and for another organization`() {
        activate()

        assertThat(status(granted = emptyArray())).isNull()
        assertThat(status(requestTenant = TenantId(UUID.randomUUID()))).isNull()
        assertThat(status(callerTenant = TenantId(UUID.randomUUID()))).isNull()
    }

    // -- assistant fixes tool (ADR 0023): the guide's advice for what fails, never generated -----------------------

    private fun fixes(
        granted: Array<String> = arrayOf("external-surface:read"),
        callerTenant: TenantId = tenantId(),
        requestTenant: TenantId = tenantId(),
    ): String? = outsideRequest {
        val caller = AssistantCaller(
            callerTenant,
            object : Permissions { override fun has(resource: String, action: String) = "$resource:$action" in granted },
            "someone",
        )
        tenants.runAs(requestTenant) { fixesTool.call(caller, emptyMap())?.facts }
    }?.joinToString("\n") { "${it.label}: ${it.value}" }

    @Test
    fun `get_external_surface_fixes gives the remediation of each failing check, never hosts or details`() {
        activate()
        complete(lastJob().id, result())

        val text = fixes()!!
        val tls = RemediationGuide.forCheck("tls_certificate")!!

        assertThat(text).contains("Certificado TLS: 1 servidor(es) em falha. ${tls.what} Porquê: ${tls.why} Como corrigir: ${tls.how}")
            .doesNotContain("SPF").doesNotContain("DNSSEC")
            .doesNotContain(DOMAIN).doesNotContain("expired")
    }

    @Test
    fun `get_external_surface_fixes is null when nothing fails, or nothing is active`() {
        assertThat(fixes()).isNull()

        activate()
        complete(lastJob().id, partialResult() + mapOf("hosts" to emptyList<Any>()))

        assertThat(fixes()).isNull()
    }

    @Test
    fun `get_external_surface_fixes is null without permission and for another organization`() {
        activate()
        complete(lastJob().id, result())

        assertThat(fixes(granted = emptyArray())).isNull()
        assertThat(fixes(requestTenant = TenantId(UUID.randomUUID()))).isNull()
        assertThat(fixes(callerTenant = TenantId(UUID.randomUUID()))).isNull()
    }

    // -- helpers ------------------------------------------------------------------------------------------------

    private fun call(role: String, request: ((MockHttpServletRequestDsl.() -> Unit)) -> ResultActionsDsl) =
        request {
            header("Authorization", "Bearer $role.${UUID.randomUUID()}.$tenant")
            if (role == "consultant") header("X-Alinha-Tenant", tenant)
        }

    private fun activate(role: String = "responsible", authorized: Boolean = true) = call(role) { auth ->
        mvc.put("$BASE/monitoring") {
            auth()
            contentType = MediaType.APPLICATION_JSON
            content = """{"authorized": $authorized}"""
        }
    }

    private fun hosts(vararg hosts: String, role: String = "responsible") = call(role) { auth ->
        mvc.put("$BASE/hosts") {
            auth()
            contentType = MediaType.APPLICATION_JSON
            content = """{"hosts": [${hosts.joinToString { "\"$it\"" }}]}"""
        }
    }

    private fun tenantId() = TenantId(UUID.fromString(tenant))

    private fun myJobs() = jobs.dispatched.filter { it.tenant.value.toString() == tenant }

    private fun lastJob() = myJobs().last()

    private fun result(domain: String = DOMAIN): Map<String, Any?> = mapOf(
        "schema" to "external-surface.result.v1",
        "domain" to domain,
        "truncated" to false,
        "domainChecks" to listOf(
            mapOf("check" to "spf", "outcome" to "PASS", "details" to mapOf("policy" to "fail")),
            mapOf("check" to "dnssec", "outcome" to "PASS", "details" to emptyMap<String, Any>()),
        ),
        "hosts" to listOf(
            mapOf(
                "host" to "www.$domain",
                "role" to "www",
                "checks" to listOf(
                    mapOf("check" to "tls_certificate", "outcome" to "FAIL", "details" to mapOf("reason" to "expired")),
                ),
            ),
        ),
    )

    private fun partialResult(): Map<String, Any?> {
        fun check(id: String, outcome: String) = mapOf("check" to id, "outcome" to outcome, "details" to emptyMap<String, Any>())
        return result() + mapOf(
            "domainChecks" to listOf(check("spf", "PASS")),
            "hosts" to listOf(
                mapOf(
                    "host" to DOMAIN, "role" to "primary",
                    "checks" to listOf(check("tls_certificate", "PASS"), check("hsts", "FAIL")),
                ),
                mapOf("host" to "www.$DOMAIN", "role" to "www", "checks" to listOf(check("tls_certificate", "UNKNOWN"))),
            ),
        )
    }

    private fun withdrawals() =
        events.stream(EvidenceWithdrawn::class.java).filter { it.tenantId.value.toString() == tenant }.toList()

    private fun put(jobId: UUID, result: Map<String, Any?>) {
        results.results[tenantId() to jobId] =
            JobResult(jobId, "evidence.collect", JobStatus.COMPLETED, 1, result, null, Instant.now())
    }

    private fun completed(jobId: UUID, requestedBy: String = "external-surface") =
        JobCompleted(tenantId(), UUID.randomUUID(), Instant.now(), jobId, "evidence.collect", requestedBy, 1)

    private fun complete(jobId: UUID, result: Map<String, Any?>) {
        put(jobId, result)
        outsideRequest { listener.on(completed(jobId)) }
    }

    private fun fail(jobId: UUID, code: String) = outsideRequest {
        listener.on(
            JobFailed(tenantId(), UUID.randomUUID(), Instant.now(), jobId, "evidence.collect", "external-surface", 1,
                JobError(code, "untrusted text")),
        )
    }

    /** In the app the listener is @Async, off any request; MockMvc leaves the last request bound to this thread. */
    private fun <T> outsideRequest(block: () -> T): T {
        RequestContextHolder.resetRequestAttributes()
        return block()
    }

    private fun announcedFor(tenant: String) =
        events.stream(EvidenceCollected::class.java).filter { it.tenantId.value.toString() == tenant }.toList()

    private fun strengths() = jdbc.queryForList(
        "select strength from externalsurface.evidence where tenant_id = ?::uuid order by collected_at", String::class.java, tenant,
    ).requireNoNulls().map(EvidenceStrength::valueOf)

    private fun audit(action: String): List<String> = jdbc.queryForList(
        "select details::text from audit.audit_event where tenant_id = ?::uuid and action = ?", String::class.java, tenant, action,
    ).requireNoNulls()

    private fun countEvidence(): Int = jdbc.queryForObject(
        "select count(*) from externalsurface.evidence where tenant_id = ?::uuid", Int::class.java, tenant,
    )!!

    private fun mappingVersions(): List<Int> = jdbc.queryForList(
        "select mapping_version from externalsurface.evidence where tenant_id = ?::uuid", Int::class.java, tenant,
    ).requireNoNulls()

    private fun scheduleCount(): Int = jdbc.queryForObject(
        "select count(*) from externalsurface.collection_schedule where tenant_id = ?::uuid", Int::class.java, tenant,
    )!!

    private fun makeDue() = jdbc.update(
        "update externalsurface.collection_schedule set next_run_at = now() - interval '1 minute' where tenant_id = ?::uuid",
        tenant,
    )

    private fun nextRunAt(): Instant = jdbc.queryForObject(
        "select next_run_at from externalsurface.collection_schedule where tenant_id = ?::uuid", java.sql.Timestamp::class.java, tenant,
    )!!.toInstant()
}
