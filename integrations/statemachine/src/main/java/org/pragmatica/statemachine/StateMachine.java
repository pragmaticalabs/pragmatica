package org.pragmatica.statemachine;

import java.util.List;
import java.util.Set;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;


/// Generic state machine service.
/// Manages state transitions based on events and configured transitions.
///
/// @param <S> State type (typically an enum)
/// @param <E> Event type (typically an enum)
/// @param <C> User context type
public interface StateMachine<S, E, C> {
    /// Creates a new state machine instance with the given ID. Creation is atomic per ID: of concurrent creates, exactly
    /// one succeeds and the others fail with [StateMachineError.AlreadyStarted].
    ///
    /// @param machineId  Unique identifier for this instance
    /// @param context    User context data
    /// @return State info for the newly created instance
    Promise<StateInfo<S>> create(String machineId, C context);

    /// Sends an event to trigger a state transition.
    ///
    /// The transition taken is the first one declared for the current state and this event whose guard holds; when none
    /// holds, the send fails with [StateMachineError.EventNotHandled].
    ///
    /// The step reads the instance, runs the exit, transition and entry actions, then records the new state by
    /// compare-and-swap against the instance it read. If a concurrent send or reset changed the instance meanwhile, the
    /// send fails with [StateMachineError.ConcurrentTransition]; if a concurrent delete removed it, the send fails with
    /// [StateMachineError.NotStarted]. In both cases the send records nothing, but its actions have already run: they
    /// are not undone.
    ///
    /// @param machineId Machine instance ID
    /// @param event     Event to process
    /// @return Updated state info after transition
    Promise<StateInfo<S>> send(String machineId, E event);

    /// Gets the current state of a machine instance.
    ///
    /// @param machineId Machine instance ID
    /// @return Current state info, or empty if not found
    Promise<Option<StateInfo<S>>> getState(String machineId);

    /// Checks if a machine instance exists.
    ///
    /// @param machineId Machine instance ID
    /// @return true if instance exists
    Promise<Boolean> exists(String machineId);

    /// Checks if a machine instance is in a final state.
    ///
    /// @param machineId Machine instance ID
    /// @return true if in final state
    Promise<Boolean> isComplete(String machineId);

    /// Gets the possible events from the current state.
    ///
    /// @param machineId Machine instance ID
    /// @return Set of valid events
    Promise<Set<E>> getAvailableEvents(String machineId);

    /// Resets a machine instance to its initial state, by compare-and-swap against the instance it read. A reset that
    /// loses to a concurrent send fails with [StateMachineError.ConcurrentTransition], one that loses to a delete with
    /// [StateMachineError.NotStarted]; either way it records nothing.
    ///
    /// @param machineId Machine instance ID
    /// @return Updated state info
    Promise<StateInfo<S>> reset(String machineId);

    /// Deletes a machine instance.
    ///
    /// @param machineId Machine instance ID
    /// @return true if instance existed and was deleted
    Promise<Boolean> delete(String machineId);

    /// Lists all machine instance IDs.
    ///
    /// @return List of machine IDs
    Promise<List<String>> listInstances();

    /// Gets the state machine definition.
    ///
    /// @return The definition
    StateMachineDefinition<S, E, C> getDefinition();

    /// Factory method to create a state machine from a definition.
    static <S, E, C> StateMachine<S, E, C> stateMachine(StateMachineDefinition<S, E, C> definition) {
        return InMemoryStateMachine.inMemoryStateMachine(definition);
    }
}
