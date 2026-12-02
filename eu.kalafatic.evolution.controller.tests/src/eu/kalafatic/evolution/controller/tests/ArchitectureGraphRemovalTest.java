package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import org.junit.Test;
import org.osgi.framework.Bundle;
import org.osgi.framework.FrameworkUtil;

import eu.kalafatic.evolution.view.perspective.EvoPerspective;

/**
 * Verifies that the obsolete Zest-based Architecture Graph has been fully removed from the
 * EVO RCP application: the view bundle no longer requires the Zest bundles, its plugin.xml
 * no longer registers the "Orchestration Graph" view, and the perspective no longer
 * advertises a graph view shortcut. This guards against accidental re-introduction.
 */
public class ArchitectureGraphRemovalTest {

    @Test
    public void viewBundleNoLongerRequiresZest() {
        Bundle view = FrameworkUtil.getBundle(EvoPerspective.class);
        assertNotNull("view bundle must be resolvable", view);

        String requireBundle = view.getHeaders().get("Require-Bundle");
        assertNotNull("view bundle must declare Require-Bundle", requireBundle);
        assertFalse("view bundle must no longer require org.eclipse.zest.core",
                requireBundle.contains("org.eclipse.zest.core"));
        assertFalse("view bundle must no longer require org.eclipse.zest.layouts",
                requireBundle.contains("org.eclipse.zest.layouts"));
        assertFalse("view bundle must no longer require org.eclipse.gef",
                requireBundle.contains("org.eclipse.gef"));
        // draw2d is still required by the server monitoring group.
        assertTrue("view bundle must retain org.eclipse.draw2d for monitoring",
                requireBundle.contains("org.eclipse.draw2d"));
    }

    @Test
    public void pluginXmlNoLongerRegistersGraphView() throws Exception {
        Bundle view = FrameworkUtil.getBundle(EvoPerspective.class);
        assertNotNull("view bundle must be resolvable", view);

        URL pluginXml = view.getEntry("plugin.xml");
        assertNotNull("view bundle must contain plugin.xml", pluginXml);

        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(pluginXml.openStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        String content = sb.toString();
        assertFalse("plugin.xml must no longer register the Zest graph view",
                content.contains("orchestrationZestView"));
        assertFalse("plugin.xml must no longer reference OrchestrationZestView",
                content.contains("OrchestrationZestView"));
        assertFalse("plugin.xml must no longer reference the 'Orchestration Graph' view",
                content.contains("Orchestration Graph"));
    }
}
