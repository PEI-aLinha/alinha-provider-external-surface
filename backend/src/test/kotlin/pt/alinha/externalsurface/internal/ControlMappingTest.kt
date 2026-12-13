package pt.alinha.externalsurface.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationEventPublisher
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.externalsurface.ExternalSurfacePlugin
import pt.alinha.externalsurface.internal.domain.SurfaceCheck
import java.nio.file.Path
import kotlin.io.path.exists

/** The production path: the real catalogues and evidence maps of the repository, read through [ControlMapping]. */
class ControlMappingTest {
    private val registry = CatalogueRegistry(
        repoRoot().resolve("frameworks").toString(),
        ApplicationEventPublisher { },
        TransactionOperations.withoutTransaction(),
    ).apply { onStartup() }
    private val mapping = ControlMapping(registry)

    @Test
    fun `every check maps to at least one control, recommendations included`() {
        SurfaceCheck.entries.forEach { assertThat(mapping.controlsFor(it)).describedAs(it.id).isNotEmpty() }
    }

    @Test
    fun `the controls of a check are the union of every offered framework's map`() {
        assertThat(mapping.controlsFor(SurfaceCheck.TLS_VERSION)).containsExactlyInAnyOrder("PR.SD-2-B", "EP.WEB-1")
        assertThat(mapping.controlsFor(SurfaceCheck.SPF)).containsExactlyInAnyOrder("PR.SP-1-B", "EP.EML-1")
        assertThat(mapping.controlsFor(SurfaceCheck.SECURITY_TXT)).containsExactlyInAnyOrder("ID.AR-7-S", "EP.WEB-2")
        // Not in the essential-practices map: NIS2 only.
        assertThat(mapping.controlsFor(SurfaceCheck.CSP)).containsExactly("PR.SP-1-B")
    }

    @Test
    fun `caa and dnssec are recommendations mapped to secure configuration`() {
        assertThat(mapping.controlsFor(SurfaceCheck.CAA)).containsExactly("PR.SP-1-B")
        assertThat(mapping.controlsFor(SurfaceCheck.DNSSEC)).containsExactly("PR.SP-1-B")
    }

    @Test
    fun `a failed recommendation is never announced, so it cannot become a gap`() {
        SurfaceCheck.entries.filter { it.informational }.forEach {
            assertThat(mapping.announces(it, passed = false)).describedAs("${it.id} fail").isFalse()
            assertThat(mapping.announces(it, passed = true)).describedAs("${it.id} pass").isTrue()
        }
        SurfaceCheck.entries.filterNot { it.informational }.forEach {
            assertThat(mapping.announces(it, passed = false)).describedAs("${it.id} fail").isTrue()
        }
    }

    @Test
    fun `every mapped control exists in its catalogue and is technical`() {
        registry.all().forEach { catalogue ->
            val map = registry.evidenceMap(catalogue.framework, catalogue.version) ?: return@forEach
            val controls = catalogue.controls.associateBy { it.id }
            map.providers.filter { it.provider == ExternalSurfacePlugin.ID }.flatMap { it.checks }.flatMap { it.controls }
                .forEach { id ->
                    assertThat(controls).describedAs("control $id in ${catalogue.framework}").containsKey(id)
                    assertThat(controls.getValue(id).technical).describedAs("control $id is technical").isTrue()
                }
        }
    }

    @Test
    fun `every check the maps list is a check of this provider, and every check is listed`() {
        val known = SurfaceCheck.entries.map { it.id }.toSet()
        registry.all().mapNotNull { registry.evidenceMap(it.framework, it.version) }.forEach { map ->
            val listed = map.providers.filter { it.provider == ExternalSurfacePlugin.ID }.flatMap { it.checks }.map { it.check }.toSet()
            assertThat(known).containsAll(listed)
        }
        val nis2 = registry.evidenceMap("nis2-qnrcs", 1)!!.providers.single { it.provider == ExternalSurfacePlugin.ID }
        assertThat(nis2.checks.map { it.check }).containsExactlyInAnyOrderElementsOf(known)
    }

    @Test
    fun `the mapping version is the sum of the offered maps' versions`() {
        val expected = registry.all().sumOf { registry.evidenceMap(it.framework, it.version)?.mappingVersion ?: 0 }

        assertThat(mapping.version()).isEqualTo(expected).isGreaterThan(2)
    }

    private fun repoRoot(): Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { it.resolve("settings.gradle.kts").exists() }
}
