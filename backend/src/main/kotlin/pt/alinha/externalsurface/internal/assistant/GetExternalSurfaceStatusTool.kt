package pt.alinha.externalsurface.internal.assistant

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.AssistantPermissionSpec
import pt.alinha.core.aigateway.AssistantTool
import pt.alinha.core.aigateway.AssistantToolResult
import pt.alinha.core.aigateway.AssistantToolSpec
import pt.alinha.core.tenant.TenantContext
import pt.alinha.externalsurface.internal.EvidenceView
import pt.alinha.externalsurface.internal.MonitoringService
import pt.alinha.externalsurface.internal.domain.MonitoringStatus
import pt.alinha.externalsurface.internal.domain.Outcome
import pt.alinha.externalsurface.internal.domain.SurfaceCheck
import java.time.LocalDate
import java.time.ZoneId

internal val LISBON: ZoneId = ZoneId.of("Europe/Lisbon")
internal val EXTERNAL_SURFACE_READ = AssistantPermissionSpec("external-surface", "read")

internal val CHECK_LABELS = mapOf(
    SurfaceCheck.TLS_VERSION to "Versão de TLS",
    SurfaceCheck.TLS_LEGACY to "Versões antigas de TLS",
    SurfaceCheck.TLS_CERTIFICATE to "Certificado TLS",
    SurfaceCheck.HTTPS_REDIRECT to "Redirecionamento para HTTPS",
    SurfaceCheck.HSTS to "HSTS",
    SurfaceCheck.CSP to "Política de segurança de conteúdos (CSP)",
    SurfaceCheck.CONTENT_TYPE_OPTIONS to "Tipo de conteúdo (nosniff)",
    SurfaceCheck.FRAME_PROTECTION to "Proteção contra enquadramento",
    SurfaceCheck.REFERRER_POLICY to "Política de referência",
    SurfaceCheck.SECURITY_TXT to "Ficheiro security.txt",
    SurfaceCheck.SPF to "SPF",
    SurfaceCheck.DKIM to "DKIM",
    SurfaceCheck.DMARC to "DMARC",
    SurfaceCheck.MTA_STS to "MTA-STS",
    SurfaceCheck.CAA to "CAA",
    SurfaceCheck.DNSSEC to "DNSSEC",
)

/**
 * What the provider shows about the organization's public surface (ADR 0023), as `GET /api/external-surface/monitoring`
 * and `/evidence` show it to whoever reads it (`external-surface:read`): whether the checks are active, the profile's
 * domain and the extra hosts the organization chose, the state and date of the last check, and per check how many hosts
 * pass, fail or gave no result. Never the evidence's details, IP addresses nor anything collected from the hosts.
 */
@Component
class GetExternalSurfaceStatusTool(
    private val service: MonitoringService,
    private val tenants: TenantContext,
) : AssistantTool {
    override val spec = AssistantToolSpec(
        name = "get_external_surface_status",
        label = "Superfície externa",
        description = "Whether the organization's external-surface checks (its public domain, web and e-mail " +
            "configuration) are active, the monitored domain and hosts, the state and date of the last check, and per " +
            "check (TLS, security headers, SPF, DKIM, DMARC...) how many hosts pass, fail or gave no result.",
        permission = EXTERNAL_SURFACE_READ,
    )

    @Transactional(readOnly = true)
    override fun call(caller: AssistantCaller, args: Map<String, Any?>): AssistantToolResult? {
        if (!caller.can(EXTERNAL_SURFACE_READ.resource, EXTERNAL_SURFACE_READ.action)) return null
        if (runCatching { tenants.current() }.getOrNull() != caller.tenant) return null
        val view = service.view()
        val facts = mutableListOf(
            AssistantFact("Verificações da superfície externa", if (view.active) "ativas" else "não ativas"),
            AssistantFact("Domínio do perfil", view.domain ?: "sem domínio no perfil"),
        )
        if (view.hosts.isNotEmpty()) {
            facts += AssistantFact(
                "Outros servidores",
                view.hosts.joinToString { if (it.inScope) it.hostname else "${it.hostname} (fora do domínio, não verificado)" },
            )
        }
        view.status?.let { facts += AssistantFact("Estado da última verificação", stateText(it, view.lastError)) }
        if (view.active || view.lastCollectedAt != null) {
            facts += AssistantFact(
                "Última verificação concluída",
                view.lastCollectedAt?.let { LocalDate.ofInstant(it, LISBON).toString() } ?: "ainda nenhuma",
            )
        }
        facts += checkFacts(service.latestEvidence())
        return AssistantToolResult(facts)
    }

    private fun stateText(status: MonitoringStatus, error: String?) = when (status) {
        MonitoringStatus.PENDING -> "em curso"
        MonitoringStatus.ACTIVE -> "concluída"
        MonitoringStatus.FAILED -> "falhou" + (error?.let { " ($it)" } ?: "")
    }

    private fun checkFacts(evidence: List<EvidenceView>): List<AssistantFact> =
        evidence.groupBy { it.check }.toSortedMap().map { (id, rows) ->
            val check = SurfaceCheck.of(id)
            val counts = Outcome.entries.associateWith { outcome -> rows.count { it.outcome == outcome } }
            AssistantFact(
                (check?.let(CHECK_LABELS::get) ?: "Verificação") + if (check?.informational == true) " (recomendação)" else "",
                "${counts.getValue(Outcome.PASS)} em conformidade, ${counts.getValue(Outcome.FAIL)} em falha, " +
                    "${counts.getValue(Outcome.UNKNOWN)} sem resultado",
            )
        }
}
