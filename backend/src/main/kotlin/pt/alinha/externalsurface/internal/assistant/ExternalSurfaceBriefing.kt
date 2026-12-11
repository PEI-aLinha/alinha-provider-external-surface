package pt.alinha.externalsurface.internal.assistant

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import pt.alinha.core.aigateway.AssistantBriefingProvider
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.BriefingAction
import pt.alinha.core.aigateway.BriefingItem
import pt.alinha.core.aigateway.BriefingSection
import pt.alinha.core.aigateway.BriefingStatus
import pt.alinha.core.tenant.TenantContext
import pt.alinha.externalsurface.internal.MonitoringService
import pt.alinha.externalsurface.internal.domain.MonitoringStatus
import pt.alinha.externalsurface.internal.domain.Outcome
import pt.alinha.externalsurface.internal.domain.SurfaceCheck
import java.time.LocalDate

/**
 * The external surface's part of the consultant's briefing (ADR 0024), as `GET /api/external-surface/monitoring` and
 * `/evidence` show it to whoever reads it (`external-surface:read`): whether the checks are active, the state and date of
 * the last check and, per check, how many hosts pass, fail or gave no result. Never the extra hosts' names, the evidence's
 * details or anything collected from a host. A recommendation (an informational check) never makes the section need
 * attention.
 */
@Component
class ExternalSurfaceBriefing(
    private val service: MonitoringService,
    private val tenants: TenantContext,
) : AssistantBriefingProvider {
    override val id = "external-surface"
    override val order = 50

    @Transactional(readOnly = true)
    override fun briefingFor(caller: AssistantCaller): BriefingSection? {
        if (!caller.can(EXTERNAL_SURFACE_READ.resource, EXTERNAL_SURFACE_READ.action)) return null
        if (runCatching { tenants.current() }.getOrNull() != caller.tenant) return null
        val view = service.view()
        if (!view.active) {
            return BriefingSection(
                id, TITLE, BriefingStatus.NONE, listOf(BriefingItem("Verificações", "não ativas", ROUTE)),
                listOf(
                    if (view.domain == null) {
                        BriefingAction(
                            "Indicar o domínio no perfil da organização",
                            "Sem domínio não é possível verificar a superfície externa.", "organization", PRIORITY_INACTIVE,
                        )
                    } else {
                        BriefingAction(
                            "Pedir ao cliente que autorize as verificações da superfície externa",
                            "As verificações do domínio ainda não foram ativadas.", ROUTE, PRIORITY_INACTIVE,
                        )
                    },
                ),
            )
        }
        val evidence = service.latestEvidence()
        val byCheck = evidence.groupBy { it.check }.toSortedMap()
        val failing = evidence.count { it.outcome == Outcome.FAIL && !it.informational }
        val state = view.status?.let { stateText(it, view.lastError) }
        val items = listOfNotNull(
            BriefingItem("Verificações", "ativas", ROUTE),
            state?.let { BriefingItem("Estado da última verificação", it, ROUTE) },
            BriefingItem(
                "Última verificação concluída",
                view.lastCollectedAt?.let { LocalDate.ofInstant(it, LISBON).toString() } ?: "ainda nenhuma", ROUTE,
            ),
        ) + byCheck.map { (id, rows) ->
            val check = SurfaceCheck.of(id)
            val counts = Outcome.entries.associateWith { outcome -> rows.count { it.outcome == outcome } }
            BriefingItem(
                (check?.let(CHECK_LABELS::get) ?: "Verificação") + if (check?.informational == true) " (recomendação)" else "",
                "${counts.getValue(Outcome.PASS)} em conformidade, ${counts.getValue(Outcome.FAIL)} em falha, " +
                    "${counts.getValue(Outcome.UNKNOWN)} sem resultado",
                ROUTE,
            )
        }
        val failed = view.status == MonitoringStatus.FAILED
        val actions = listOfNotNull(
            BriefingAction(
                "Resolver a falha da verificação da superfície externa",
                "A última verificação falhou${view.lastError?.let { " ($it)" } ?: ""}.", ROUTE, PRIORITY_FAILED,
            ).takeIf { failed },
            BriefingAction(
                "Rever as verificações da superfície externa em falha", "$failing verificação(ões) em falha na última verificação.",
                ROUTE, PRIORITY_CHECKS,
            ).takeIf { failing > 0 },
        )
        return BriefingSection(id, TITLE, if (failed || failing > 0) BriefingStatus.ATTENTION else BriefingStatus.OK, items, actions)
    }

    private fun stateText(status: MonitoringStatus, error: String?) = when (status) {
        MonitoringStatus.PENDING -> "em curso"
        MonitoringStatus.ACTIVE -> "concluída"
        MonitoringStatus.FAILED -> "falhou" + (error?.let { " ($it)" } ?: "")
    }

    private companion object {
        const val TITLE = "Superfície externa"
        const val ROUTE = "integrations/external-surface"
        const val PRIORITY_FAILED = 30
        const val PRIORITY_CHECKS = 42
        const val PRIORITY_INACTIVE = 56
    }
}
