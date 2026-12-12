package pt.alinha.externalsurface.internal

import org.springframework.stereotype.Component
import pt.alinha.externalsurface.api.ExternalSurfaceApi
import pt.alinha.externalsurface.api.RemediationGuide
import pt.alinha.externalsurface.api.SurfaceEvidence
import pt.alinha.externalsurface.internal.domain.Outcome
import java.util.UUID

@Component
class ExternalSurfaceApiImpl(private val service: MonitoringService) : ExternalSurfaceApi {
    override fun evidence(evidenceId: UUID): SurfaceEvidence? = service.evidence(evidenceId)?.let {
        SurfaceEvidence(
            id = it.id,
            domain = it.domain,
            host = it.host,
            check = it.check.id,
            outcome = it.outcome.name,
            controlIds = it.controlIds,
            strength = it.strength,
            mappingVersion = it.mappingVersion,
            collectedAt = it.collectedAt,
            remediation = RemediationGuide.forCheck(it.check.id).takeIf { _ -> it.outcome == Outcome.FAIL },
        )
    }
}
