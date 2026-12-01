package eu.kalafatic.evolution.view.application;

import java.awt.GraphicsEnvironment;
import java.io.File;

import org.eclipse.core.runtime.Platform;
import eu.kalafatic.evolution.controller.orchestration.ServerManager;
import org.eclipse.equinox.app.IApplication;
import org.eclipse.equinox.app.IApplicationContext;
import org.eclipse.osgi.service.datalocation.Location;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.internal.ide.ChooseWorkspaceData;
import org.eclipse.ui.internal.ide.ChooseWorkspaceDialog;

/**
 * This class controls all aspects of the application's execution
 */
public class Application implements IApplication {
	
	@Override
	public Object start(IApplicationContext context) throws Exception {
		String[] args = (String[]) context.getArguments().get(IApplicationContext.APPLICATION_ARGS);
		boolean serverOnly = false;
		int port = 28080;
		if (args != null) {
			for (int i = 0; i < args.length; i++) {
				if ("--server".equals(args[i])) {
					serverOnly = true;
				} else if ("--port".equals(args[i]) && i + 1 < args.length) {
					try {
						port = Integer.parseInt(args[++i]);
					} catch (NumberFormatException ignored) {}
				} else if (args[i] != null && args[i].startsWith("--port=")) {
					try {
						port = Integer.parseInt(args[i].substring("--port=".length()));
					} catch (NumberFormatException ignored) {}
				}
			}
		}

		final int finalPort = port;
		if (serverOnly) {
			System.out.println("Starting Evolution in SERVER-ONLY mode on port " + finalPort + "...");
			startPrimaryIfConfigured(finalPort);
			System.out.println("Server is running. Press Ctrl+C to stop.");
			while (true) {
				Thread.sleep(1000);
			}
		}

		// UI-mode server startup is normally owned by
		// ApplicationWorkbenchWindowAdvisor.autoStartEvoServers(). A UI setup
		// failure (context menu, help filter, perspective) must not leave the
		// product without its main HTTP server, so the application also
		// schedules a guarded default startup. ServerManager is idempotent and
		// serializes startup, so both paths are safe.
		startServersInBackground(finalPort);

		Display display = PlatformUI.createDisplay();
		try {
			if (!checkWorkspace(display, args)) {
				return IApplication.EXIT_OK;
			}

			int returnCode = PlatformUI.createAndRunWorkbench(display, new ApplicationWorkbenchAdvisor());
			if (returnCode == PlatformUI.RETURN_RESTART)
				return IApplication.EXIT_RESTART;
			else
				return IApplication.EXIT_OK;
		} finally {
			display.dispose();
		}
		
	}

	/**
	 * Checks if a workspace is selected and prompts the user if not.
	 *
	 * @param display the display
	 * @return true if a workspace is selected, false otherwise
	 */
	private boolean checkWorkspace(Display display, String[] args) {
		Location instanceLoc = Platform.getInstanceLocation();

		// if workspace is already set (e.g. via -data), we're good
		if (instanceLoc.isSet()) {
			return true;
		}

		// Check for self-dev / automated flags or custom variant directory
		boolean isSelfDev = false;
		String variantPath = null;
		if (args != null) {
			for (int i = 0; i < args.length; i++) {
				if ("--mode=SELF_DEV".equals(args[i])) {
					isSelfDev = true;
				} else if (args[i].startsWith("--variant=")) {
					variantPath = args[i].substring("--variant=".length());
				} else if ("--variant".equals(args[i]) && i + 1 < args.length) {
					variantPath = args[++i];
				}
			}
		}

		if (isSelfDev || variantPath != null || GraphicsEnvironment.isHeadless()) {
			File wsDir;
			if (variantPath != null && !variantPath.isEmpty()) {
				File variantDir = new File(variantPath);
				wsDir = new File(variantDir, "workspace");
			} else {
				wsDir = new File(System.getProperty("user.dir"), "workspace");
			}
			if (!wsDir.exists()) {
				wsDir.mkdirs();
			}
			try {
				System.out.println("[Application] Auto-selecting workspace for automated run: " + wsDir.getAbsolutePath());
				instanceLoc.setURL(wsDir.toURI().toURL(), true);
				return true;
			} catch (Exception e) {
				System.err.println("[Application] Failed to auto-set workspace location: " + e.getMessage());
				e.printStackTrace();
				return false;
			}
		}

		// Show workspace selection dialog
		ChooseWorkspaceData launchData = new ChooseWorkspaceData(Platform.getConfigurationLocation().getURL());
		ChooseWorkspaceDialog dialog = new ChooseWorkspaceDialog(null, launchData, false, true);
		dialog.prompt(false);

		String selection = launchData.getSelection();
		if (selection == null) {
			return false;
		}

		// Persist the selection so it is remembered on next launch
		launchData.writePersistedData();

		try {
			// Set the instance location to the selected workspace
			instanceLoc.setURL(new File(selection).toURI().toURL(), true);
			return true;
		} catch (Exception e) {
			e.printStackTrace();
			return false;
		}
	}

	@Override
	public void stop() {
		if (!PlatformUI.isWorkbenchRunning())
			return;
		final IWorkbench workbench = PlatformUI.getWorkbench();
		final Display display = workbench.getDisplay();
		display.syncExec(() -> {
			if (!display.isDisposed())
				workbench.close();
		});
	}

	/**
	 * Guarantees the default server startup for a UI launch without blocking the
	 * workbench. The workbench advisor still runs the full autoStartAll()
	 * sequence; this guard covers the case where UI initialization fails before
	 * that job is scheduled, and retries a transient primary-port conflict.
	 */
	private static void startServersInBackground(int port) {
		Thread t = new Thread(() -> {
			try {
				// Give the workbench/model a moment to initialize so persisted
				// server settings are respected.
				Thread.sleep(5000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
			ServerManager sm = ServerManager.getInstance();
			try {
				if (!sm.isWebServerEnabled()) {
					sm.applyWebServerDisabledState();
					System.out.println("[Application] EVO web server disabled by configuration "
							+ "(webServer.enabled=false).");
					return;
				}
				if (!sm.isWebServerAutoStart()) {
					System.out.println("[Application] EVO web server auto-start disabled by "
							+ "configuration (webServer.autoStart=false).");
					return;
				}
				if (sm.isRunning(sm.getPort())) {
					System.out.println("[Application] Primary HTTP server already running on port "
							+ sm.getPort() + ".");
					return;
				}
				System.out.println("[Application] Starting EVO HTTP servers by default...");
				sm.autoStartAll().join();
				for (int attempt = 0; attempt < 6 && !sm.isRunning(sm.getPort()); attempt++) {
					if (attempt > 0) {
						Thread.sleep(5000);
					}
					try {
						sm.start(sm.getPort());
					} catch (Throwable e) {
						System.out.println("[Application] Primary HTTP server attempt "
								+ (attempt + 1) + " failed: " + e.getMessage());
					}
				}
				if (sm.isRunning(sm.getPort())) {
					System.out.println("[Application] Primary HTTP server is running on port "
							+ sm.getPort() + ".");
				} else {
					System.out.println("[Application] Primary HTTP server did not start on port "
							+ sm.getPort() + ". Check the port conflict diagnostics.");
				}
			} catch (Throwable e) {
				System.out.println("[Application] Default EVO server startup failed: "
						+ e.getMessage());
			}
		}, "EVO-Default-Server-Start");
		t.setDaemon(true);
		t.start();
	}

	/**
	 * Starts the primary web server when the persistent configuration allows it:
	 * webServer.enabled=false keeps it disabled, webServer.autoStart=false skips
	 * the automatic start (the RCP Web Interface menu or the CLI can start it).
	 */
	private static void startPrimaryIfConfigured(int port) throws Exception {
		if (!ServerManager.getInstance().isWebServerEnabled()) {
			ServerManager.getInstance().applyWebServerDisabledState();
			System.out.println("Evolution: web server disabled (webServer.enabled=false). "
					+ "Backend services run without a web interface.");
			return;
		}
		if (!ServerManager.getInstance().isWebServerAutoStart()) {
			System.out.println("Evolution: web server auto-start disabled "
					+ "(webServer.autoStart=false). Start it from the Web Interface menu.");
			return;
		}
		System.out.println("Starting Evolution background server on port " + port + "...");
		ServerManager.getInstance().start(port);
		System.out.println("Evolution background server started on port " + port);
	}
}
