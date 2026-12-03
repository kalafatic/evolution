/*******************************************************************************
 * Copyright (c) 2010, Petr Kalafatic (gemini@kalafatic.eu).
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the GNU GPL Version 3
 * which accompanies this distribution, and is available at
 * http://www.gnu.org/licenses/gpl.txt
 *
 * Contributors:
 *     Petr Kalafatic - initial API and implementation
 ******************************************************************************/
package eu.kalafatic.evolution.view.application;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.util.List;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IWorkspace;
import org.eclipse.core.resources.IWorkspaceRoot;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProduct;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.action.MenuManager;
import org.eclipse.jface.preference.IPreferenceStore;
import org.eclipse.jface.util.LocalSelectionTransfer;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.swt.SWT;
import org.eclipse.swt.dnd.FileTransfer;
import org.eclipse.swt.events.DisposeEvent;
import org.eclipse.swt.events.DisposeListener;
import org.eclipse.swt.events.ShellAdapter;
import org.eclipse.swt.events.ShellEvent;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.ToolTip;
import org.eclipse.swt.widgets.Tray;
import org.eclipse.swt.widgets.TrayItem;
import org.eclipse.ui.IPerspectiveDescriptor;
import org.eclipse.ui.IPerspectiveListener;
import org.eclipse.ui.IWindowListener;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchPreferenceConstants;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PartInitException;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.application.ActionBarAdvisor;
import org.eclipse.ui.application.IActionBarConfigurer;
import org.eclipse.ui.application.IWorkbenchWindowConfigurer;
import org.eclipse.ui.application.WorkbenchWindowAdvisor;
import org.eclipse.ui.part.EditorInputTransfer;
import org.eclipse.ui.part.FileEditorInput;
import org.eclipse.ui.part.MarkerTransfer;
import org.eclipse.ui.part.ResourceTransfer;
import org.osgi.framework.Version;

import eu.kalafatic.evolution.controller.AppData;
import eu.kalafatic.evolution.controller.log.Log;
import eu.kalafatic.evolution.controller.splashHandlers.EvolutionSplashHandler;
import eu.kalafatic.evolution.controller.splashHandlers.ISplashUser;
import eu.kalafatic.evolution.controller.splashHandlers.EvolutionSplashHandler.GSHf;
import eu.kalafatic.evolution.controller.tools.EclipseGitEvoTool;


import eu.kalafatic.evolution.view.provider.ProjectManager;
import eu.kalafatic.utils.constants.FCoreImageConstants;



/**
 * The Class class ApplicationWorkbenchWindowAdvisor.
 * @author Petr Kalafatic
 * @project Gemini
 * @version 3.0.0
 */
public class ApplicationWorkbenchWindowAdvisor extends WorkbenchWindowAdvisor implements ISplashUser {

	/** The tray item. */
	private TrayItem trayItem;

	/** The tray image. */
	private Image trayImage;

	/** The tip. */
	private ToolTip tip;

	/** The display. */
	private Display display;

	/** The splash. */
	private static EvolutionSplashHandler splash;

	/** The action bar advisor. */
	private ApplicationActionBarAdvisor actionBarAdvisor;

	/** The window. */
	private IWorkbenchWindow window;

	private IPreferenceStore apiStore;

	/**
	 * Instantiates a new application workbench window advisor.
	 * @param configurer the configurer
	 */
	public ApplicationWorkbenchWindowAdvisor(IWorkbenchWindowConfigurer configurer) {
		super(configurer);
	}

	
	/*
	 * (non-Javadoc)
	 * @see org.eclipse.ui.application.WorkbenchWindowAdvisor#createActionBarAdvisor (org.eclipse.ui.application.IActionBarConfigurer)
	 */
	@Override
	public ActionBarAdvisor createActionBarAdvisor(IActionBarConfigurer configurer) {
		actionBarAdvisor = new ApplicationActionBarAdvisor(configurer);
		return actionBarAdvisor;
	}
	
	/*
	 * (non-Javadoc)
	 * @see org.eclipse.ui.application.WorkbenchWindowAdvisor#preWindowOpen()
	 */
	@Override
	public void preWindowOpen() {
		IWorkbenchWindowConfigurer configurer = getWindowConfigurer();
		configurer.setInitialSize(new Point(800, 600));
		configurer.setShowCoolBar(true);
		configurer.setShowStatusLine(true);
		configurer.setShowPerspectiveBar(true);
		//configurer.setShowFastViewBars(true);
		configurer.setShowMenuBar(true);
		configurer.setShowProgressIndicator(true);

		// add the drag and drop support for the editor area
		configurer.addEditorAreaTransfer(ResourceTransfer.getInstance());
		configurer.addEditorAreaTransfer(FileTransfer.getInstance());
		configurer.addEditorAreaTransfer(MarkerTransfer.getInstance());
		configurer.addEditorAreaTransfer(LocalSelectionTransfer.getTransfer());
		configurer.addEditorAreaTransfer(EditorInputTransfer.getInstance());
		// configurer
		// .configureEditorAreaDropListener(new
		// EditorAreaDropAdapter(configurer.getWindow()));
		
		    
	    // Safe product name retrieval
	    String productName = "Evolution View"; // Default fallback
	    IProduct product = Platform.getProduct();
	    if (product != null && product.getName() != null) {
	        productName = product.getName();
	    }
	    
	    configurer.setTitle(productName);

//		final String product = Platform.getProduct().getName();
//		Version version = Version.parseVersion(Platform.getProduct().getDefiningBundle().getHeaders().get(org.osgi.framework.Constants.BUNDLE_VERSION));
//		configurer.setTitle(product + " v" + version.getMajor() + "." + version.getMinor() + "." + version.getMicro());

		apiStore = PlatformUI.getPreferenceStore();
		apiStore.setValue(IWorkbenchPreferenceConstants.DOCK_PERSPECTIVE_BAR, "TOP_LEFT");

	}

	@Override
	public void postWindowOpen() {
		super.postWindowOpen();

		Log.redirectSystemStreams();

		// Start the default HTTP servers before any optional UI setup. A failure
		// in the global context menu or help filter must never leave the product
		// without its main HTTP server.
		autoStartEvoServers();

		//window = getWindowConfigurer().getWindow();

		// test
		// openUpdatePopup();

		//trayItem = initTrayItem(window);

//		if (trayItem != null) {
//			createMinimize();
//			hookPopupMenu();
//
//			window.getShell().setImage(FCoreImageConstants.GEMINI_IMG);
//		}
		// Activator.processMessages();
//		CMDUtils.getInstance().runAfterStart();
//		AppUtils.getInstance().createProject(Platform.getProduct().getName());
		//initListeners();
//		setUpPreferences();
		
//		createProject(Platform.getProduct().getName());
//		openMultiPageEditor();

		// Install Global EVO Context Menu Listener across all controls
		try {
			eu.kalafatic.evolution.view.menu.EvoGlobalContextMenuManager.getInstance().install();
		} catch (Throwable t) {
			Log.log("[AUTO_SERVER_STARTUP] Global context menu install failed (server startup "
					+ "already scheduled): " + t.getMessage());
		}

		// Family UX Standard v1.0: F1 context help mapped from the active part
		installF1ContextHelpFilter();

		// Post-Startup Process & Memory Monitoring Report
		logPostStartupReport();
	}

	/**
	 * Installs a display filter opening the EVO help page at a context anchor
	 * when plain F1 (no modifiers) is pressed: evonavigator/projectexplorer
	 * parts map to #navigator, the multi-page editor/tools to #editor,
	 * properties to #properties, unknown parts to #context.
	 */
	private void installF1ContextHelpFilter() {
		try {
			final IWorkbenchWindow fWindow = getWindowConfigurer().getWindow();
			Display display = fWindow.getShell().getDisplay();
			display.addFilter(SWT.KeyDown, new Listener() {
				@Override
				public void handleEvent(Event event) {
					if (event.keyCode != SWT.F1) {
						return;
					}
					// Plain F1 only (ignore Ctrl/Shift/Alt/Command combinations)
					if ((event.stateMask & (SWT.MOD1 | SWT.MOD2 | SWT.MOD3 | SWT.MOD4)) != 0) {
						return;
					}
					String partId = null;
					try {
						IWorkbenchPage page = fWindow.getActivePage();
						if (page != null && page.getActivePart() != null) {
							partId = page.getActivePart().getSite().getId();
						}
					} catch (Throwable t) {
						partId = null;
					}
					eu.kalafatic.evolution.view.workbench.HelpLauncher.contextHelpFor(partId);
				}
			});
		} catch (Throwable t) {
			Log.log("[F1_HELP] Could not install F1 context help filter: " + t.getMessage());
		}
	}

	private void autoStartEvoServers() {
		// Honor the persistent configuration: webServer.enabled=false keeps every
		// web surface disabled, webServer.autoStart=false skips the automatic
		// startup (the Web Interface menu or the settings page can start them).
		eu.kalafatic.evolution.controller.orchestration.ServerManager sm =
				eu.kalafatic.evolution.controller.orchestration.ServerManager.getInstance();
		if (!sm.isWebServerEnabled()) {
			sm.applyWebServerDisabledState();
			Log.log("[AUTO_SERVER_STARTUP] Web server disabled (webServer.enabled=false); "
					+ "skipping automatic startup.");
			return;
		}
		if (!sm.isWebServerAutoStart()) {
			Log.log("[AUTO_SERVER_STARTUP] Web server auto-start disabled "
					+ "(webServer.autoStart=false); skipping automatic startup.");
			return;
		}
		Job serverStartupJob = new Job("EVO Automatic Server Startup") {
			@Override
			protected IStatus run(IProgressMonitor monitor) {
				try {
					eu.kalafatic.evolution.controller.orchestration.ServerManager.getInstance().autoStartAll().join();
					try {
						eu.kalafatic.evolution.controller.orchestration.EvolutionServer.logOsgiStatusDiagnostics();
					} catch (Throwable ignored) {
						// diagnostics only
					}
				} catch (Throwable t) {
					Log.log("[AUTO_SERVER_STARTUP] Error during server startup: " + t.getMessage());
				}
				return Status.OK_STATUS;
			}
		};
		serverStartupJob.setSystem(true);
		serverStartupJob.setUser(false);
		serverStartupJob.setPriority(Job.SHORT);
		serverStartupJob.schedule();
	}

	private void logPostStartupReport() {
		try {
			Runtime rt = Runtime.getRuntime();
			long maxMemMb = rt.maxMemory() / (1024 * 1024);
			long totalMemMb = rt.totalMemory() / (1024 * 1024);
			long freeMemMb = rt.freeMemory() / (1024 * 1024);
			long usedMemMb = totalMemMb - freeMemMb;

			StringBuilder sb = new StringBuilder();
			sb.append("\n================================================================================\n");
			sb.append("EVO POST-STARTUP PROCESS & MEMORY MONITORING REPORT\n");
			sb.append("--------------------------------------------------------------------------------\n");
			sb.append(String.format("JVM Memory       : Used=%d MB, Free=%d MB, Total=%d MB, Max=%d MB\n", usedMemMb, freeMemMb, totalMemMb, maxMemMb));

			// List Active Eclipse Jobs
			Job[] jobs = Job.getJobManager().find(null);
			sb.append("Active Jobs      : ").append(jobs != null ? jobs.length : 0).append("\n");
			if (jobs != null && jobs.length > 0) {
				for (Job j : jobs) {
					int state = j.getState();
					String stateStr = switch (state) {
						case Job.RUNNING -> "RUNNING";
						case Job.WAITING -> "WAITING";
						case Job.SLEEPING -> "SLEEPING";
						default -> "IDLE";
					};
					sb.append("  - Job: ").append(j.getName()).append(" [State: ").append(stateStr).append(", Priority: ").append(j.getPriority()).append("]\n");
				}
			} else {
				sb.append("  - No background jobs currently running or scheduled.\n");
			}

			// Active Services & Configured Ports
			try {
				List<eu.kalafatic.evolution.controller.resource.EvoService> services = eu.kalafatic.evolution.controller.resource.ResourceManager.getInstance().getServices();
				sb.append("Configured Services:\n");
				for (var s : services) {
					sb.append(String.format("  - %-12s : %s:%d (Enabled: %s)\n", s.getId(), s.getHost(), s.getPort(), s.isEnabled()));
				}
			} catch (Throwable t) {
				sb.append("  - Services info unavailable: ").append(t.getMessage()).append("\n");
			}

			// Authoritative runtime state per server (real state, not configuration).
			try {
				List<eu.kalafatic.evolution.controller.orchestration.ServerEntry> entries =
						eu.kalafatic.evolution.controller.orchestration.ServerManager.getInstance().getServerEntries();
				sb.append("Runtime Server States:\n");
				if (entries.isEmpty()) {
					sb.append("  - (no server entries registered)\n");
				}
				for (eu.kalafatic.evolution.controller.orchestration.ServerEntry e : entries) {
					String state = String.valueOf(e.getState());
					sb.append(String.format("  - %-20s : %s (state=%s%s)\n", e.getServiceId(),
							e.getEndpointUrl(), state,
							e.getLastError() != null ? ", error=" + e.getLastError() : ""));
				}
			} catch (Throwable t) {
				sb.append("  - Runtime server states unavailable: ").append(t.getMessage()).append("\n");
			}

			sb.append("System Status    : Workbench initialization complete. Auto-scanning disabled.\n");
			sb.append("================================================================================\n");

			Log.log(sb.toString());
		} catch (Throwable t) {
			Log.log("[STARTUP_MONITOR] Error generating post-startup report: " + t.getMessage());
		}
	}
	
	

/*
		 * (non-Javadoc)
		 * @see org.eclipse.ui.application.WorkbenchWindowAdvisor#dispose()
		 */
		@Override
		public void dispose() {
			if (trayImage != null) {
				trayImage.dispose();
				trayItem.dispose();
			}
		}

		/**
		 * Creates the minimize.
		 */
		private void createMinimize() {
			window.getShell().addShellListener(new ShellAdapter() {
				@Override
				public void shellIconified(ShellEvent e) {
					window.getShell().setVisible(false);
				}
			});

			trayItem.addListener(SWT.DefaultSelection, new Listener() {
				@Override
				public void handleEvent(Event event) {
					Shell shell = window.getShell();
					if (!shell.isVisible()) {
						shell.setVisible(true);
						window.getShell().setMinimized(false);
					}
				}
			});
		}

	
	public IProject createProject(String projectName) {
		try {
			if (projectName == null || projectName.isEmpty()) {
				projectName = "TestProject";
			}
			final String fileName = "Project.xml";

			IWorkspace workspace = ResourcesPlugin.getWorkspace();
			IWorkspaceRoot root = workspace.getRoot();
			IProject project = root.getProject(projectName);

			if (!project.exists()) {
				project.create(null);
			}
			if (!project.isOpen()) {
				project.open(null);
			}

			IFile file = project.getFile(fileName);
			if (!file.exists()) {
				String content = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
						"<orchestration:EvoProject xmi:version=\"2.0\" xmlns:xmi=\"http://www.omg.org/XMI\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"\n" +
						"    xmlns:orchestration=\"http://example.com/orchestration\" name=\"" + projectName + "\">\n" +
						"  <orchestrations name=\"Default Orchestration\" id=\"orch_default\"/>\n" +
						"</orchestration:EvoProject>";
				InputStream source = new ByteArrayInputStream(content.getBytes());
				file.create(source, IResource.NONE, null);
			}

			IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
			IWorkbenchPage page = window.getActivePage();

			try {
				page.openEditor(
						new FileEditorInput(file),
						"eu.kalafatic.evolution.view.editors.MultiPageEditor"
				);
			} catch (PartInitException e) {
				e.printStackTrace();
			}

			return project;
		} catch (CoreException e) {
			e.printStackTrace();
		}
		return null;
	}

	private IFile getFile() {
		final String testProjectName = "TestProject";
		final String fileName = "Orchestrator.orchestration";
		return ResourcesPlugin.getWorkspace()
				.getRoot()
				.getProject(testProjectName)
				.getFile(fileName);
	}

	private void openMultiPageEditor() {
		try {
			final String testProjectName = "TestProject";
			final String fileName = "Project.xml";

			IWorkspace workspace = ResourcesPlugin.getWorkspace();
			IWorkspaceRoot root = workspace.getRoot();
			IProject project = root.getProject(testProjectName);

			if (!project.exists()) {
				project.create(null);
			}
			if (!project.isOpen()) {
				project.open(null);
			}

			IFile file = project.getFile(fileName);
			if (!file.exists()) {
				String content = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
						"<orchestration:EvoProject xmi:version=\"2.0\" xmlns:xmi=\"http://www.omg.org/XMI\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"\n" +
						"    xmlns:orchestration=\"http://example.com/orchestration\" name=\"TestProject\">\n" +
						"  <orchestrations name=\"Default Orchestration\" id=\"orch_default\"/>\n" +
						"</orchestration:EvoProject>";
				InputStream source = new ByteArrayInputStream(content.getBytes());
				file.create(source, IResource.NONE, null);
			}

			IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
			IWorkbenchPage page = window.getActivePage();

			try {
				page.openEditor(
						new FileEditorInput(file),
						"eu.kalafatic.evolution.view.editors.MultiPageEditor"
				);
			} catch (PartInitException e) {
				e.printStackTrace();
			}
		} catch (CoreException e) {
			e.printStackTrace();
		}
	}

	/**
	 * Gets the splash.
	 * @return the splash
	 */
		@SuppressWarnings({ "unused" })
		private EvolutionSplashHandler getSplash() {
			if (splash == null) {

				IProduct product = Platform.getProduct();
				if (product != null) {
					// splash = (EvolutionSplashHandler) SplashHandlerFactory.findSplashHandlerFor(product);
				}
				if (splash == null) {
					splash = new EvolutionSplashHandler();
				}
			}
			return splash;
		}

		// ---------------------------------------------------------------

		/**
		 * Hook popup menu.
		 */
		private void hookPopupMenu() {
			trayItem.addListener(SWT.MenuDetect, new Listener() {
				@Override
				public void handleEvent(Event event) {
					MenuManager trayMenu = new MenuManager();
					Menu menu = trayMenu.createContextMenu(window.getShell());
					actionBarAdvisor.fillTrayItem(trayMenu);
					menu.setVisible(true);
				}
			});
		}

		// ---------------------------------------------------------------

		/**
		 * Inits the tray item.
		 * @param window the window
		 * @return the tray item
		 */
		private TrayItem initTrayItem(IWorkbenchWindow window) {
			try {
				final Tray tray = window.getShell().getDisplay().getSystemTray();
				trayItem = new TrayItem(tray, SWT.NONE);
				trayItem.setImage(FCoreImageConstants.GEMINI_IMG);
				trayItem.setToolTipText("Evolution");

				tip = new ToolTip(window.getShell(), SWT.BALLOON | SWT.ICON_INFORMATION);
				tip.setAutoHide(true);
				trayItem.setToolTip(tip);

				AppData.getInstance().setTrayItem(trayItem);

				trayItem.addDisposeListener(new DisposeListener() {
					@Override
					public void widgetDisposed(DisposeEvent e) {
						if (e.getSource() instanceof TrayItem) {
							TrayItem item = (TrayItem) e.getSource();
							item.dispose();
							item = null;
						}
					}
				});
			} catch (Exception e) {
				Log.log(e.getMessage());
			}
			return trayItem;
		}

		// ---------------------------------------------------------------

		/**
		 * Inits the listeners.
		 */
		private void initListeners() {
			PlatformUI.getWorkbench().addWindowListener(new IWindowListener() {
				@Override
				public void windowOpened(IWorkbenchWindow window) {}

				@Override
				public void windowDeactivated(IWorkbenchWindow window) {}

				@Override
				public void windowClosed(IWorkbenchWindow window) {
					endPlugin();
				}

				@Override
				public void windowActivated(IWorkbenchWindow window) {}
			});

			window.addPerspectiveListener(new IPerspectiveListener() {

				@Override
				public void perspectiveActivated(IWorkbenchPage page, IPerspectiveDescriptor perspective) {
					// if (page.isEditorAreaVisible()) {
					// IEditorReference[] editores = page.getEditorReferences();
					// if (editores.length <= 0) {
					// page.setEditorAreaVisible(false);
					// }
					// }
				}

				@Override
				public void perspectiveChanged(IWorkbenchPage page, IPerspectiveDescriptor perspective, String changeId) {}
			});
		}

		// ---------------------------------------------------------------




		/*
		 * (non-Javadoc)
		 * @see eu.kalafatic.gemini.core.interfaces.ISplashUser#endWithProgress()
		 */
		@Override
		public void endWithProgress(final EvolutionSplashHandler splashHandler) {
			try {
				splashHandler.startSubTask("Stopping modules ...", (GSHf.FLAG & ~GSHf.VISIBLE));
				Thread.sleep(500);

			} catch (Exception e) {
				Log.log(e.getMessage());
			}
		}

		// ---------------------------------------------------------------


		/**
		 * End plugin.
		 */
		private void endPlugin() {
			display = getCurrentDisplay(Display.getCurrent().getThread());

			display.asyncExec(new Runnable() {

				Thread finishThread = new Thread() {
					@Override
					public void run() {
						finishApplications(splash);
					};
				};

				Thread pendingThread = new Thread() {
					@Override
					public void run() {
						splash.runPending();
					};
				};

				@Override
				public void run() {
					try {
						splash = (EvolutionSplashHandler) AppData.getInstance().getSplashHandler();
						splash.setEndSplash(true);
						Shell shell = splash.createUI(display);
						splash.init(shell);
						splash.setMonitor();

						splash.getBundleProgressMonitor();

						shell.open();

						pendingThread.start();
						finishThread.start();

						while (((GSHf.FLAG & GSHf.DONE) == 0)) {
							if (display.getThread() == Thread.currentThread()) {
								splash.update();
								Thread.sleep(250);
							}
						}
					} catch (Exception e) {
						Log.log(e.getMessage());
					} finally {
						if (splash != null) {
							splash.done();
						}
					}
				}

				// --------------------------------------------------------------

				private void finishApplications(EvolutionSplashHandler splashHandler) {
					try {
						final List<ISplashUser> splashUsers = AppData.getInstance().getSplashUsersUsers();

						final int users = splashUsers.size() + 1;

						int oneAlpha = (users > 0) ? (200 / (users * 4)) : 0;

						int alpha = splashHandler.getAlpha();

						splashHandler.startTask("Closing Gemini ", users * 100);

						for (ISplashUser iSplashUser : splashUsers) {
							splashHandler.setAlpha(alpha -= oneAlpha / 2);

							iSplashUser.endWithProgress(splashHandler);
							Thread.sleep(500);

							splashHandler.setAlpha(alpha -= oneAlpha / 2);
							Thread.sleep(500);

							GSHf.FLAG |= GSHf.TASK_END;
						}
						GSHf.FLAG |= GSHf.TASK_END;
						Thread.sleep(500);

					} catch (Exception e) {
						Log.log(e.getMessage());
					} finally {
						GSHf.FLAG = GSHf.DONE;
					}
				}
			});
		}

		// ---------------------------------------------------------------

		/**
		 * Gets the current display.
		 * @param currentSession the current thread
		 * @return the current display
		 */
		private Display getCurrentDisplay(Thread currentSession) {
			Display display = null;
			if ((display = Display.getDefault()) != null) {
				return display;
			} else if ((display = Display.getCurrent()) != null) {
				return display;
			} else if ((display = Display.findDisplay(currentSession)) != null) {
				return display;
			}
			return display;
		}


		
}
