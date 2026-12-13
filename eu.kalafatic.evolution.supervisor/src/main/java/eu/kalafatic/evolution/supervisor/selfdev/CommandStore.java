package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Durable command records under {@code <session>/commands/}.
 *
 * <p>Every accepted command has a stable commandId and is persisted before it is
 * executed, so a client can query the command after a timeout or a Supervisor
 * restart. A repeated commandId or idempotencyKey returns the recorded command
 * rather than executing the action twice.</p>
 */
public final class CommandStore {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final File commandsDir;

    public CommandStore(File sessionDir) {
        this.commandsDir = new File(sessionDir, "commands");
        if (!commandsDir.exists()) {
            commandsDir.mkdirs();
        }
    }

    public synchronized SelfDevCommand save(SelfDevCommand command) throws IOException {
        if (command == null || command.getCommandId() == null) {
            throw new IllegalArgumentException("command and commandId are required");
        }
        if (!command.getCommandId().matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) {
            throw new IllegalArgumentException("Invalid commandId: " + command.getCommandId());
        }
        Files.createDirectories(commandsDir.toPath());
        Path target = new File(commandsDir, command.getCommandId() + ".json").toPath();
        Path temp = new File(commandsDir, command.getCommandId() + ".json.tmp").toPath();
        Files.writeString(temp, MAPPER.writerWithDefaultPrettyPrinter()
                .writeValueAsString(command.toMap()), StandardCharsets.UTF_8);
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return command;
    }

    public synchronized SelfDevCommand findById(String commandId) {
        if (commandId == null || commandId.isBlank()
                || !commandId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) {
            return null;
        }
        return read(new File(commandsDir, commandId + ".json"));
    }

    public synchronized SelfDevCommand findByIdempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        for (SelfDevCommand command : list()) {
            if (key.equals(command.getIdempotencyKey())) {
                return command;
            }
        }
        return null;
    }

    public synchronized List<SelfDevCommand> list() {
        List<SelfDevCommand> commands = new ArrayList<>();
        File[] files = commandsDir.listFiles((dir, name) -> name.endsWith(".json"));
        if (files == null) {
            return commands;
        }
        for (File file : files) {
            SelfDevCommand command = read(file);
            if (command != null) {
                commands.add(command);
            }
        }
        commands.sort((a, b) -> {
            String left = a.getCreatedAt() == null ? "" : a.getCreatedAt();
            String right = b.getCreatedAt() == null ? "" : b.getCreatedAt();
            return left.compareTo(right);
        });
        return commands;
    }

    /**
     * Marks commands that were accepted but not completed before a Supervisor
     * restart. The record remains queryable; the action is not re-executed.
     */
    public synchronized void recoverIncomplete(EventJournal journal) {
        for (SelfDevCommand command : list()) {
            if (command.getStatus() == SelfDevCommand.Status.RECEIVED
                    || command.getStatus() == SelfDevCommand.Status.ACCEPTED) {
                command.setStatus(SelfDevCommand.Status.FAILED);
                command.setMessage("Supervisor restarted before the command completed;"
                        + " the recorded command ID remains queryable.");
                try {
                    save(command);
                } catch (IOException e) {
                    System.err.println("[SELF-DEV][COMMANDS] Failed to persist recovered command: "
                            + e.getMessage());
                }
                if (journal != null) {
                    journal.append(SessionEventType.COMMAND_FAILED, "WARNING",
                            "Command " + command.getCommandId() + " (" + command.getType()
                                    + ") was interrupted by a Supervisor restart",
                            null, command.getCommandId(), null,
                            EventJournal.details("commandType",
                                    command.getType() == null ? null : command.getType().name()));
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private SelfDevCommand read(File file) {
        if (file == null || !file.exists()) {
            return null;
        }
        try {
            Map<String, Object> map = MAPPER.readValue(file, Map.class);
            return SelfDevCommand.fromMap(map);
        } catch (Exception e) {
            System.err.println("[SELF-DEV][COMMANDS] Failed to read " + file.getName() + ": "
                    + e.getMessage());
            return null;
        }
    }
}
