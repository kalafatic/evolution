package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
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

    /**
     * Guards the exact Eclipse PDE build.properties conditions that made the GPU bundle
     * unresolvable in the IDE. When any of them is violated PDE marks the project with
     * fatal {@code org.eclipse.pde.core.problem} markers, the bundle is not exported to the
     * requiredPlugins classpath container, and {@code forge.trainer} fails with
     * "The import eu.kalafatic.evolution.gpu cannot be resolved".
     */
    @Test
    public void wrapperBuildPropertiesArePdeConsistent() throws Exception {
        File wrapperDir = new File(repoRoot(), "eu.kalafatic.evolution.gpu.bundle");
        File buildProperties = new File(wrapperDir, "build.properties");
        assertTrue("gpu.bundle/build.properties must exist", buildProperties.isFile());

        Properties bp = new Properties();
        try (InputStream is = new java.io.FileInputStream(buildProperties)) {
            bp.load(is);
        }

        // The wrapper owns no source (all classes live in the embedded lib/gpu.jar), so it
        // must declare neither source.. nor output... A source.. pointing at a missing folder
        // triggers "The folder 'X' does not exist in the workspace", and an output.. pointing
        // at a never-created output folder (e.g. bin/) triggers "The folder 'bin/' does not
        // exist". Either error marks the bundle unresolvable and breaks forge.trainer's
        // Require-Bundle with "The import eu.kalafatic.evolution.gpu cannot be resolved".
        assertNull("source-less wrapper must not declare a source.. entry", bp.getProperty("source.."));
        assertNull("source-less wrapper must not declare an output.. entry", bp.getProperty("output.."));

        // The embedded native jar must actually be packed into the OSGi bundle.
        String binIncludes = bp.getProperty("bin.includes");
        assertNotNull("build.properties bin.includes is required", binIncludes);
        assertTrue("bin.includes must pack META-INF/", binIncludes.contains("META-INF/"));
        assertTrue("bin.includes must pack lib/ (the embedded GPU jar)", binIncludes.contains("lib/"));
    }

    /**
     * The wrapper has no source of its own; Jackson is only referenced by the embedded jar at
     * runtime. A mandatory Jackson Import-Package makes Eclipse PDE report an unsatisfied
     * constraint and refuse to resolve the bundle. Keep every Jackson import optional.
     */
    @Test
    public void wrapperJacksonImportsStayOptional() throws Exception {
        File wrapperManifest = repoFile("eu.kalafatic.evolution.gpu.bundle", "META-INF", "MANIFEST.MF");
        Manifest m = readManifest(wrapperManifest);
        String imports = m.getMainAttributes().getValue("Import-Package");
        if (imports == null) {
            return; // no package imports is also a valid (resolvable) configuration
        }
        for (String clause : splitHeaderClauses(imports)) {
            if (clause.contains("com.fasterxml.jackson")) {
                assertTrue("Jackson import must stay resolution:=optional: " + clause.trim(),
                        clause.contains("resolution:=optional"));
            }
        }
    }

    /**
     * The jar that actually ships inside the wrapper must not carry its own OSGi identity;
     * otherwise PDE sees a second bundle with the same exported packages (a duplicate
     * Bundle-SymbolicName) and resolution becomes ambiguous.
     */
    @Test
    public void embeddedGpuJarHasNoOsgiIdentity() throws Exception {
        File gpuJar = repoFile("eu.kalafatic.evolution.gpu.bundle", "lib", "gpu.jar");
        try (JarFile jf = new JarFile(gpuJar)) {
            Manifest m = jf.getManifest();
            assertNotNull("lib/gpu.jar must carry a manifest", m);
            assertNull("embedded lib/gpu.jar must not declare Bundle-SymbolicName"
                            + " (a duplicate OSGi identity breaks PDE resolution)",
                    m.getMainAttributes().getValue("Bundle-SymbolicName"));
            assertNull("embedded lib/gpu.jar must not declare Export-Package",
                    m.getMainAttributes().getValue("Export-Package"));
        }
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

    private static File repoRoot() {
        return findRepoRoot(new File(System.getProperty("user.dir")));
    }

    /**
     * Splits an OSGi header value into clauses, honouring double-quoted strings so that a
     * comma inside a version range (e.g. {@code [2.17.0,3.0.0)}) does not split a clause.
     */
    private static List<String> splitHeaderClauses(String header) {
        List<String> clauses = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < header.length(); i++) {
            char c = header.charAt(i);
            if (c == '"') {
                inQuote = !inQuote;
            }
            if (c == ',' && !inQuote) {
                clauses.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            clauses.add(current.toString());
        }
        return clauses;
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
