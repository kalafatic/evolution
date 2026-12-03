package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

import org.junit.Test;

/**
 * Build-time regression guard for the EVO GPU module OSGi wiring.
 *
 * <p>This test fails fast when a manifest or packaging change would silently break Forge
 * CUDA initialization. It validates, against the actual source-tree artifacts:</p>
 * <ul>
 *   <li>the OSGi wrapper bundle ({@code eu.kalafatic.evolution.gpu.bundle}) keeps the
 *       authoritative {@code Bundle-SymbolicName: eu.kalafatic.evolution.gpu} and exports
 *       the {@code eu.kalafatic.evolution.gpu.trainer} package (missing-export guard);</li>
 *   <li>the embedded {@code lib/gpu.jar} actually contains {@code GpuTrainingEngine} and its
 *       nested {@code Config} type (missing-class guard);</li>
 *   <li>the {@code forge.trainer} consumer declares a dependency on the GPU bundle
 *       (missing-dependency guard);</li>
 *   <li>the standalone native source jar no longer claims the same symbolic name as the
 *       wrapper (duplicate-identity guard);</li>
 *   <li>the EVO feature still includes the GPU bundle (product-configuration guard).</li>
 * </ul>
 *
 * <p>The assertions are filesystem-based (not OSGi-runtime based) so they execute in the
 * standard Tycho test runtime even when the optional GPU bundle is not resolved there.</p>
 */
public class GpuBundleWiringTest {

    private static final String WRAPPER_SYMBOLIC = "eu.kalafatic.evolution.gpu";
    private static final String TRAINER_PACKAGE = "eu.kalafatic.evolution.gpu.trainer";
    private static final String GPU_ENGINE_CLASS = "eu/kalafatic/evolution/gpu/trainer/GpuTrainingEngine.class";
    private static final String GPU_CONFIG_CLASS = "eu/kalafatic/evolution/gpu/trainer/GpuTrainingEngine$Config.class";

    @Test
    public void gpuWrapperBundleExportsTrainerPackage() throws Exception {
        File wrapperManifest = repoFile("eu.kalafatic.evolution.gpu.bundle", "META-INF", "MANIFEST.MF");
        Manifest m = readManifest(wrapperManifest);

        assertEquals("wrapper must keep the authoritative symbolic name",
                WRAPPER_SYMBOLIC, header(m, "Bundle-SymbolicName"));
        assertTrue("wrapper must export " + TRAINER_PACKAGE,
                header(m, "Export-Package").contains(TRAINER_PACKAGE));
        assertTrue("wrapper must embed lib/gpu.jar via Bundle-ClassPath",
                header(m, "Bundle-ClassPath").contains("lib/gpu.jar"));
    }

    @Test
    public void embeddedGpuJarContainsEngineAndConfig() throws Exception {
        File gpuJar = repoFile("eu.kalafatic.evolution.gpu.bundle", "lib", "gpu.jar");
        assertTrue("embedded lib/gpu.jar must exist", gpuJar.isFile());

        Set<String> entries = new HashSet<>();
        try (JarFile jf = new JarFile(gpuJar)) {
            java.util.Enumeration<JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                entries.add(en.nextElement().getName());
            }
        }
        assertTrue("lib/gpu.jar must contain GpuTrainingEngine (" + GPU_ENGINE_CLASS + ")",
                entries.contains(GPU_ENGINE_CLASS));
        assertTrue("lib/gpu.jar must contain GpuTrainingEngine$Config (" + GPU_CONFIG_CLASS + ")",
                entries.contains(GPU_CONFIG_CLASS));
    }

    @Test
    public void forgeTrainerRequiresGpuBundle() throws Exception {
        File trainerManifest = repoFile("eu.kalafatic.evolution.forge.trainer", "META-INF", "MANIFEST.MF");
        Manifest m = readManifest(trainerManifest);
        assertTrue("forge.trainer must require the GPU bundle",
                header(m, "Require-Bundle").contains(WRAPPER_SYMBOLIC));
    }

    @Test
    public void standaloneNativeJarIsPlainLibraryJar() throws Exception {
        File nativeManifest = repoFile("eu.kalafatic.evolution.gpu", "META-INF", "MANIFEST.MF");
        Manifest m = readManifest(nativeManifest);
        // The standalone native jar is a plain library jar embedded via Bundle-ClassPath,
        // so it must carry no OSGi identity of its own: only the wrapper bundle
        // (eu.kalafatic.evolution.gpu) is the authoritative OSGi bundle. A nested-jar
        // Bundle-SymbolicName/Export-Package would make Eclipse PDE's classpath resolution
        // ambiguous and break "The import eu.kalafatic.evolution.gpu cannot be resolved".
        assertNull("standalone native jar must not declare a Bundle-SymbolicName",
                m.getMainAttributes().getValue("Bundle-SymbolicName"));
        assertNull("standalone native jar must not declare Export-Package",
                m.getMainAttributes().getValue("Export-Package"));
    }

    @Test
    public void featureIncludesGpuBundle() throws Exception {
        File featureXml = repoFile("eu.kalafatic.evolution.feature", "feature.xml");
        String content = readText(featureXml);
        assertTrue("feature.xml must include the GPU bundle (id=\"" + WRAPPER_SYMBOLIC + "\")",
                content.contains("id=\"" + WRAPPER_SYMBOLIC + "\""));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /**
     * Locates a file in the repository tree relative to the reactor root. The test runtime
     * working directory is the test bundle directory, whose parent is the repository root.
     */
    private static File repoFile(String... segments) {
        File dir = new File(System.getProperty("user.dir"));
        // Walk up until we find the aggregator pom.xml, then resolve the segments beneath it.
        File root = findRepoRoot(dir);
        File f = root;
        for (String s : segments) {
            f = new File(f, s);
        }
        return f;
    }

    private static File findRepoRoot(File start) {
        File dir = start.getAbsoluteFile();
        while (dir != null) {
            File pom = new File(dir, "pom.xml");
            if (pom.isFile() && isReactorRoot(pom)) {
                return dir;
            }
            dir = dir.getParentFile();
        }
        // Fallback: user.dir's parent (test bundle lives directly under the reactor root).
        return start.getParentFile();
    }

    /**
     * Identifies the true Tycho reactor root pom: {@code <packaging>pom</packaging>} plus a
     * {@code <modules>} block. Child bundle poms reference the aggregator only in their
     * {@code <parent>} block, so a literal artifact-id match is not a reliable discriminator.
     */
    private static boolean isReactorRoot(File pom) {
        try {
            String content = readText(pom);
            return content.contains("<packaging>pom</packaging>")
                    && content.contains("<modules>");
        } catch (IOException e) {
            return false;
        }
    }

    private static Manifest readManifest(File f) throws IOException {
        try (InputStream is = new java.io.FileInputStream(f)) {
            return new Manifest(is);
        }
    }

    private static String header(Manifest m, String name) {
        String v = m.getMainAttributes().getValue(name);
        assertNotNull("manifest header missing: " + name, v);
        return v;
    }

    private static String readText(File f) throws IOException {
        return new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
    }
}
