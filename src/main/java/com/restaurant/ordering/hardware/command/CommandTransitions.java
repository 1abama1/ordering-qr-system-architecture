package com.restaurant.ordering.hardware.command;

import static com.restaurant.ordering.hardware.contract.HardwareTypes.*;

import com.restaurant.ordering.common.exception.ApiException;

/** Protocol result ordering is monotonic; terminal results never regress. */
public final class CommandTransitions {
    private CommandTransitions() {}

    public static CommandState apply(CommandState current, Action action, EventKind event) {
        if (!current.active()) return current;
        if (event == EventKind.RECEIVED || event == EventKind.SENT) return current;
        if (event == EventKind.FAULT || event == EventKind.NEEDS_INSPECTION)
            return CommandState.NEEDS_INSPECTION;
        if (event == EventKind.REJECTED)
            return current == CommandState.LEASED || current == CommandState.DISPATCHED
                    ? CommandState.FAILED
                    : CommandState.NEEDS_INSPECTION;
        if (current == CommandState.QUEUED || current == CommandState.LEASED)
            throw ApiException.conflict(
                    "INVALID_COMMAND_TRANSITION", "Command has not been dispatched");
        if (event == EventKind.ACKNOWLEDGED)
            return current == CommandState.MOVING ? current : CommandState.ACKNOWLEDGED;
        if (action == Action.MOVE_TO_TABLE) {
            if (event == EventKind.MOVING) return CommandState.MOVING;
            if (event == EventKind.TIMED_DONE && current == CommandState.MOVING)
                return CommandState.TIMED_DONE;
            if (event == EventKind.ARRIVED) return CommandState.ARRIVED;
        } else if (action == Action.REQUEST_STATUS && event == EventKind.STATUS
                || action == Action.REQUEST_STOP && event == EventKind.STOPPED)
            return CommandState.SUCCEEDED;
        throw ApiException.conflict(
                "INVALID_COMMAND_TRANSITION", "Event does not match command action");
    }
}
