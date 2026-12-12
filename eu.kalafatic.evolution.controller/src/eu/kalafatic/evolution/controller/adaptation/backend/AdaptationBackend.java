package eu.kalafatic.evolution.controller.adaptation.backend;

import java.nio.file.Path;

/** Stable adaptation backend contract. Only the controller/UI depends on it. */
public interface AdaptationBackend {
    boolean isAvailable();
    BackendCapabilities capabilities();
    Process start(String operation, Path jobDir) throws Exception;
    boolean isAlive();
    long pid();
    int waitFor(long timeoutMs) throws InterruptedException;
    void requestPause();
    void cancel(long graceMs);
}
