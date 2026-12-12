package pt.alinha.externalsurface.internal.assistant

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.AssistantTool
import pt.alinha.core.aigateway.AssistantToolResult
import pt.alinha.core.aigateway.AssistantToolSpec
import pt.alinha.core.tenant.TenantContext
import pt.alinha.externalsurface.internal.MonitoringService
import pt.alinha.externalsurface.internal.domain.Outcome
import pt.alinha.externalsurface.internal.domain.SurfaceCheck

/**
 * How to fix what currently fails (ADR 0023): for each check that fails on at least one host, the provider's written
 * remediation (what / why / how, `api.RemediationGuide`) and how many hosts fail it. The text is ours, deterministic and
 * not generated; the assistant explains it and the person decides. Same permission and privacy rules as
 * [GetExternalSurfaceStatusTool]: only check labels and counts, never host names, addresses or the evidence's details.
 * Required checks come before recommendations. Null when the caller may not see it or nothing fails.
 */
@Component
class GetExternalSurfaceFixesTool(
    private val service: MonitoringService,
    private val tenants: TenantContext,
) : AssistantTool {
    override val spec = AssistantToolSpec(
        name = "get_external_surface_fixes",
        label = "Correções da superfície externa",
        description = "How to fix the external-surface checks that currently fail (TLS, security headers, SPF, DKIM, " +
            "DMARC...): per failing check, how many hosts fail it and the written remediation (what, why, how). Use it " +
            "when asked how to fix or improve the organization's public web or e-mail security. No host names or details.",
        permission = EXTERNAL_SURFACE_READ,
    )

    @Transactional(readOnly = true)
    override fun call(caller: AssistantCaller, args: Map<String, Any?>): AssistantToolResult? {
        if (!caller.can(EXTERNAL_SURFACE_READ.resource, EXTERNAL_SURFACE_READ.action)) return null
        if (runCatching { tenants.current() }.getOrNull() != caller.tenant) return null
        val failing = service.latestEvidence().filter { it.outcome == Outcome.FAIL }
            .groupBy { it.check }
            .filterValues { rows -> rows.any { it.remediation != null } }
            .toList()
            .sortedWith(compareBy({ it.second.first().informational }, { -it.second.size }, { it.first }))
        if (failing.isEmpty()) return null
        val max = AssistantContextSection.MAX_FACTS
        val shown = if (failing.size > max) failing.take(max - 1) else failing
        val facts = shown.map { (id, rows) ->
            val check = SurfaceCheck.of(id)
            val fix = rows.firstNotNullOf { it.remediation }
            AssistantFact(
                (check?.let(CHECK_LABELS::get) ?: "Verificação") + if (rows.first().informational) " (recomendação)" else "",
                "${rows.size} servidor(es) em falha. ${fix.what} Porquê: ${fix.why} Como corrigir: ${fix.how}",
            )
        }
        val more = failing.size - shown.size
        return AssistantToolResult(if (more > 0) facts + AssistantFact("Outras verificações em falha", "mais $more, não mostradas") else facts)
    }
}
