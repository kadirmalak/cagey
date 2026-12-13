package io.github.kadirmalak.cagey.transport;

import io.github.kadirmalak.cagey.docker.ContainerFileInstaller;
import io.github.kadirmalak.cagey.docker.DockerExecutable;
import io.github.kadirmalak.cagey.docker.ResolvedContainer;
import io.github.kadirmalak.cagey.protocol.AgentBackend;
import io.github.kadirmalak.cagey.protocol.AgentEvent;
import io.github.kadirmalak.cagey.protocol.AgentRequest;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class DockerExecAgentClient implements AgentClient {

    private static final int MAX_STDERR_CHARS = 8_192;

    @FunctionalInterface
    public interface ProcessStarter {
        Process start(List<String> cmd) throws IOException;
    }

    private final Supplier<DockerExecConfig> configProvider;
    private final Executor executor;
    private final ProcessStarter processStarter;
    private final ContainerFileInstaller installer;
    private final BridgeScript bridge;

    public DockerExecAgentClient(
            Supplier<DockerExecConfig> configProvider,
            Executor executor,
            ContainerFileInstaller installer,
            BridgeScript bridge
    ) {
        this(configProvider, executor, cmd -> new ProcessBuilder(cmd).start(), installer, bridge);
    }

    public DockerExecAgentClient(
            Supplier<DockerExecConfig> configProvider,
            Executor executor,
            ProcessStarter processStarter,
            ContainerFileInstaller installer,
            BridgeScript bridge
    ) {
        this.configProvider = configProvider;
        this.executor = executor;
        this.processStarter = processStarter;
        this.installer = installer;
        this.bridge = bridge;
    }

    public static List<String> splitCommandArgs(String command) {
        List<String> result = new ArrayList<>();
        if (command == null || command.isBlank()) {
            return result;
        }

        StringBuilder current = new StringBuilder();
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean escaping = false;

        for (char ch : command.trim().toCharArray()) {
            if (escaping) {
                current.append(ch);
                escaping = false;
            } else if (ch == '\\' && !inSingleQuote) {
                escaping = true;
            } else if (ch == '\'' && !inDoubleQuote) {
                inSingleQuote = !inSingleQuote;
            } else if (ch == '"' && !inSingleQuote) {
                inDoubleQuote = !inDoubleQuote;
            } else if (Character.isWhitespace(ch) && !inSingleQuote && !inDoubleQuote) {
                if (!current.isEmpty()) {
                    result.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(ch);
            }
        }
        if (!current.isEmpty()) {
            result.add(current.toString());
        }
        return List.copyOf(result);
    }

    public static List<String> buildDockerExecCommand(
            DockerExecConfig config,
            ResolvedContainer target,
            AgentBackend backend,
            String bridgePath
    ) {
        String dockerBin = DockerExecutable.resolve(config.dockerExecutable());

        List<String> cmd = new ArrayList<>();
        cmd.add(dockerBin);
        cmd.add("exec");
        cmd.add("-i");
        if (target.workspacePath() != null && !target.workspacePath().isBlank()) {
            cmd.add("-w");
            cmd.add(target.workspacePath().trim());
        }
        cmd.add(target.containerName().trim());
        cmd.add("python3");
        cmd.add(bridgePath);
        cmd.add("--adapter");
        cmd.add(backend.adapter());
        if (backend == AgentBackend.CODEX) {
            cmd.add("--timeout-seconds");
            cmd.add(String.valueOf(Math.max(1, config.timeoutSeconds())));
        }
        return List.copyOf(cmd);
    }

    @Override
    public AgentRequestHandle send(
            ResolvedContainer target,
            AgentRequest req,
            Consumer<AgentEvent> onEvent,
            Runnable onComplete
    ) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicReference<Process> activeProcess = new AtomicReference<>();

        AgentRequestHandle handle = () -> {
            if (cancelled.compareAndSet(false, true)) {
                Process proc = activeProcess.get();
                if (proc != null) {
                    stopRequest(proc, req.config().backend());
                }
            }
        };

        executor.execute(() -> runExec(target, req, onEvent, onComplete, cancelled, activeProcess));
        return handle;
    }

    private void runExec(
            ResolvedContainer target,
            AgentRequest req,
            Consumer<AgentEvent> onEvent,
            Runnable onComplete,
            AtomicBoolean cancelled,
            AtomicReference<Process> activeProcess
    ) {
        if (cancelled.get()) {
            onComplete.run();
            return;
        }

        // The plugin's own copy of the bridge, so the container never runs an outdated one.
        ContainerFileInstaller.InstallResult installed =
                installer.installIfMissing(target.containerName(), bridge.containerPath(), bridge.content());
        if (!installed.success()) {
            onEvent.accept(new AgentEvent.Error("BRIDGE_INSTALL_FAILED", installed.message()));
            onComplete.run();
            return;
        }
        // Copying takes a moment; the request may have been cancelled meanwhile.
        if (cancelled.get()) {
            onComplete.run();
            return;
        }

        DockerExecConfig config = configProvider.get();
        List<String> cmd;
        try {
            cmd = buildDockerExecCommand(config, target, req.config().backend(), bridge.containerPath());
        } catch (Exception ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : "Invalid Docker exec configuration";
            onEvent.accept(new AgentEvent.Error("INVALID_CONFIG", msg));
            onComplete.run();
            return;
        }

        Process proc;
        try {
            proc = processStarter.start(cmd);
        } catch (Exception ex) {
            onEvent.accept(new AgentEvent.Error(
                    "DOCKER_LAUNCH_FAILED",
                    "Failed to start '" + cmd.get(0) + "': " + ex.getMessage()
            ));
            onComplete.run();
            return;
        }
        activeProcess.set(proc);

        if (cancelled.get()) {
            proc.destroyForcibly();
            onComplete.run();
            return;
        }

        AtomicBoolean timedOut = new AtomicBoolean(false);
        ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "cagey-timeout");
            thread.setDaemon(true);
            return thread;
        });
        long timeoutSec = Math.max(1, config.timeoutSeconds());
        watchdog.schedule(() -> {
            if (proc.isAlive()) {
                timedOut.set(true);
                stopRequest(proc, req.config().backend());
            }
        }, timeoutSec, TimeUnit.SECONDS);

        StringBuilder stderrBuf = new StringBuilder();
        Thread stderrThread = startStderrDrain(proc, stderrBuf);

        boolean sawTerminal = false;
        try {
            OutputStreamWriter writer = new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8);
            writer.write(NdjsonEventParser.serializeRequest(req));
            writer.write("\n");
            writer.flush();
            if (req.config().backend() != AgentBackend.CODEX) {
                writer.close();
            }

            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8)
            )) {
                String line;
                while ((line = reader.readLine()) != null && !cancelled.get()) {
                    AgentEvent event = NdjsonEventParser.parseEventLine(line);
                    if (event == null || timedOut.get()) {
                        continue;
                    }
                    if (event instanceof AgentEvent.Done || event instanceof AgentEvent.Error) {
                        sawTerminal = true;
                    }
                    onEvent.accept(event);
                }
            }

            int exitCode = proc.waitFor();
            stderrThread.join(2_000);

            if (!cancelled.get() && !sawTerminal) {
                if (timedOut.get()) {
                    onEvent.accept(new AgentEvent.Error(
                            "TIMEOUT",
                            "Agent request timed out after " + timeoutSec + "s."
                    ));
                } else if (exitCode != 0) {
                    String stderrMsg = stderrBuf.toString().trim();
                    String detail = stderrMsg.isEmpty()
                            ? "docker exec exited with code " + exitCode
                            : stderrMsg;
                    onEvent.accept(new AgentEvent.Error("DOCKER_EXEC_FAILED", detail));
                } else if (req.config().backend() != AgentBackend.CODEX) {
                    onEvent.accept(new AgentEvent.Done(0L, List.of()));
                } else {
                    onEvent.accept(new AgentEvent.Error("TRANSPORT_ERROR", "Codex disconnected before the turn ended."));
                }
            }
        } catch (Exception ex) {
            if (!cancelled.get() && !sawTerminal) {
                String msg = timedOut.get()
                        ? "Agent request timed out after " + timeoutSec + "s."
                        : "Error communicating with container '" + target.containerName() + "': " + ex.getMessage();
                onEvent.accept(new AgentEvent.Error(timedOut.get() ? "TIMEOUT" : "TRANSPORT_ERROR", msg));
            }
        } finally {
            watchdog.shutdownNow();
            if (proc.isAlive()) {
                proc.destroyForcibly();
            }
            onComplete.run();
        }
    }

    private static void stopRequest(Process proc, AgentBackend backend) {
        if (backend != AgentBackend.CODEX) {
            proc.destroyForcibly();
            return;
        }
        // Closing stdin lets the bridge interrupt the turn before ending this Docker exec.
        CompletableFuture.runAsync(() -> {
            try {
                proc.getOutputStream().close();
            } catch (IOException ignored) {
                // Docker may have already disconnected.
            }
        });
        CompletableFuture.delayedExecutor(5, TimeUnit.SECONDS).execute(proc::destroyForcibly);
    }

    private Thread startStderrDrain(Process proc, StringBuilder stderrBuf) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8)
            )) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (stderrBuf.length() < MAX_STDERR_CHARS) {
                        if (!stderrBuf.isEmpty()) {
                            stderrBuf.append('\n');
                        }
                        stderrBuf.append(line);
                    }
                }
            } catch (IOException ignored) {
                // Stream closed when process terminated.
            }
        }, "cagey-stderr");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }
}
