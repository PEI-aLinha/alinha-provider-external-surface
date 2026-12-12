package pt.alinha.externalsurface.internal

import org.springframework.stereotype.Component
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.externalsurface.ExternalSurfacePlugin
import pt.alinha.externalsurface.internal.domain.SurfaceCheck

/**
 * Which catalogue controls each check is technical evidence for. The mapping is data, not code: it is read from the
 * evidence maps (`frameworks/<framework>/evidence-v<n>.yaml`, alinha#29) of every offered framework version, so one
 * result reaches the NIS2/QNRCS assessment and the essential-practices one alike. Deterministic and versioned (RNF05):
 * every stored evidence row keeps the [version] it was mapped with, the sum of the maps' `mappingVersion`.
 *
 * Informational checks (caa, dnssec) are recommendations: they are mapped, but a failure must never become a
 * compliance gap for an SME (the engine turns any NOT_SATISFIED result of a technical level into a gap). So they are
 * announced as evidence only when they pass: see [announces].
 */
@Component("externalSurfaceControlMapping")
class ControlMapping(private val catalogues: CatalogueRegistry) {
    /** The mapping version to store with this run's evidence. */
    fun version(): Int = catalogues.evidenceMappingVersion()

    fun controlsFor(check: SurfaceCheck): Set<String> = catalogues.evidenceControlsFor(ExternalSurfacePlugin.ID, check.id)

    /**
     * Whether a [passed] result of [check] is published as `EvidenceCollected`. A failure of an informational check is
     * stored and shown as a recommendation, never announced, so it cannot create a gap; a pass of one supports its
     * controls like any other.
     */
    fun announces(check: SurfaceCheck, passed: Boolean): Boolean = passed || !check.informational
}
