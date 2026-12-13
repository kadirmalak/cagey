package io.github.kadirmalak.cagey.protocol;

import java.util.List;

public sealed interface AgentEvent
        permits AgentEvent.Status, AgentEvent.Delta, AgentEvent.Session, AgentEvent.Done, AgentEvent.Error {

    record Status(
            String message
    ) implements AgentEvent {
    }

    record Delta(
            String markdown
    ) implements AgentEvent {
    }

    /** The conversation that answered: `new`, `resumed` from the stored ID, or `continued`. */
    record Session(
            String sessionId,
            String origin
    ) implements AgentEvent {
    }

    record Done(
            long durationMs,
            List<String> modifiedFiles
    ) implements AgentEvent {
        public Done {
            modifiedFiles = modifiedFiles == null ? List.of() : List.copyOf(modifiedFiles);
        }
    }

    record Error(
            String code,
            String message
    ) implements AgentEvent {
    }
}
