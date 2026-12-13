package eu.kalafatic.evolution.controller.tests;

import java.security.CodeSource;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

import org.junit.Test;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Guard against stale PDE development-bundle classes (forensic report §5).
 *
 * <p>The Dec-11 production run executed a {@code GpuTrainingAdapter} compiled hours before the
 * run even though the repository source had been repaired, because the runtime-evo PDE dev
 * workspace pointed at each project's {@code bin/} directory. A green test run therefore did
 * not prove that the repaired implementation was the one executed.</p>
 *
 * <p>This test records and asserts the CLASSPATH ORIGIN of the classes that implement the
 * repaired behaviour. Under Tycho/surefire they must come from a built bundle artifact
 * ({@code .../target/...}), never from a PDE incremental {@code bin/} directory. If this test
 * fails, the test JVM is running development-mode classes and every other result in the run
 * must be treated as unproven for the production bundle.</p>
 */
public class RuntimeClassOriginTest {

    private static String originOf(Class<?> type) {
        CodeSource cs = type.getProtectionDomain().getCodeSource();
        return cs == null || cs.getLocation() == null ? null : cs.getLocation().getPath();
    }

    private static void assertBuiltBundleOrigin(Class<?> type) {
        String origin = originOf(type);
        assertNotNull("no code source for " + type.getName() + " — cannot prove which build executed", origin);
        String normalized = origin.replace('\\', '/');
        assertTrue("stale PDE dev-mode class detected for " + type.getName() + ": " + normalized,
                !normalized.matches(".*/eu\\.kalafatic[^/]*/bin/.*"));
        assertTrue("class " + type.getName() + " must come from a built bundle artifact, was: " + normalized,
                normalized.contains("/target/"));
        System.out.println("[RUNTIME-CLASS-ORIGIN] " + type.getSimpleName() + " -> " + normalized);
    }

    @Test
    public void repairedClassesAreLoadedFromBuiltBundlesNotPdeBinDirectories() {
        assertBuiltBundleOrigin(GpuTrainingAdapter.class);
        assertBuiltBundleOrigin(EvoLlmTrainer.class);
        assertBuiltBundleOrigin(LLMDarwinEngine.class);
    }
}
