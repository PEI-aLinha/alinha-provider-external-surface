package pt.alinha.externalsurface.internal

import org.springframework.stereotype.Component
import pt.alinha.externalsurface.ExternalSurfacePlugin
import pt.alinha.externalsurface.api.RemediationGuide
import pt.alinha.externalsurface.internal.domain.CheckKind
import pt.alinha.externalsurface.internal.domain.Outcome
import pt.alinha.pluginapi.EvidenceDescriber
import pt.alinha.pluginapi.EvidenceDescription
import java.util.UUID

/** Lets features describe this plugin's evidence without depending on it (plugin-api `EvidenceDescriber`). */
@Component
class SurfaceEvidenceDescriber(private val service: MonitoringService) : EvidenceDescriber {
    override val provider: String = ExternalSurfacePlugin.ID

    override fun describe(evidenceId: UUID): EvidenceDescription? = service.evidence(evidenceId)?.let {
        val failed = it.outcome == Outcome.FAIL
        val guide = RemediationGuide.forCheck(it.check.id).takeIf { failed }
        val isDomain = it.check.kind == CheckKind.DOMAIN
        EvidenceDescription(if (isDomain) it.domain else it.host, isDomain, it.check.id, failed, guide?.what, guide?.why)
    }
}
