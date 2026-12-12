package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;

import org.eclipse.core.runtime.Platform;
import org.junit.Test;
import org.osgi.framework.Bundle;

/** Resource-level acceptance for the integrated Adaptation Studio. */
public class ForgeAdaptationUiResourceIntegrityTest {

    private static String read(String path) throws Exception {
        Bundle b = Platform.getBundle("eu.kalafatic.evolution.controller");
        assertNotNull(b);
        java.net.URL url = b.getEntry(path);
        assertNotNull("resource missing: " + path, url);
        try (InputStream in = url.openStream();
             BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return r.lines().collect(Collectors.joining("\n"));
        }
    }

    @Test
    public void testForgeLinksToAdaptationStudio() throws Exception {
        String forge = read("eu/kalafatic/evolution/controller/orchestration/forge.html");
        assertTrue(forge.contains("adaptation.html"));
        assertTrue(forge.contains("Adaptation Studio"));
    }

    @Test
    public void testAdaptationStudioHasAllWorkspacesAndRealEndpoints() throws Exception {
        String html = read("eu/kalafatic/evolution/controller/orchestration/adaptation.html");
        for (String tab : new String[]{"tab-model", "tab-dataset", "tab-strategy", "tab-training",
                "tab-evaluation", "tab-decisions", "tab-deployment"}) {
            assertTrue("missing workspace: " + tab, html.contains(tab));
        }
        for (String endpoint : new String[]{"/adaptation/health", "/adaptation/inspect",
                "/adaptation/datasets/inspect", "/adaptation/datasets/preview",
                "/adaptation/datasets/prepare", "/adaptation/jobs", "/adaptation/deployment"}) {
            assertTrue("missing endpoint: " + endpoint, html.contains(endpoint));
        }
        for (String action : new String[]{"start", "pause", "resume", "cancel", "evaluate", "export", "promote", "register"}) {
            assertTrue("missing job action: " + action, html.contains("jobAction('" + action + "')")
                    || html.contains("'/promote'") || html.contains("registerJob"));
        }
        assertTrue("must show backend availability", html.contains("backendBadge"));
        assertTrue("must show live metrics", html.contains("progressBar") && html.contains("metrics"));
        assertTrue("must show comparison", html.contains("loadComparison"));
        assertTrue("must show deployment", html.contains("deploymentResult"));
        assertTrue("must show activation status", html.contains("deploymentStatus"));
        assertTrue("must expose activation control", html.contains("activateJob"));
        assertTrue("must expose rollback control", html.contains("rollbackDeployment"));
        assertTrue("activation needs a real smoke-test warning",
                html.toLowerCase().contains("smoke test"));
    }
}
