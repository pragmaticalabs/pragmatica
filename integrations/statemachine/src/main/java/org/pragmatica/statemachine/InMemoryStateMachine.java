package org.pragmatica.statemachine;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Unit.unit;


/// In-memory implementation of StateMachine.
/// Uses ConcurrentHashMap for thread-safe storage.
final class InMemoryStateMachine<S, E, C> implements StateMachine<S, E, C> {
    private final StateMachineDefinition<S, E, C> definition;
    private final ConcurrentHashMap<String, MachineInstance<S, C>> instances;

    private InMemoryStateMachine(StateMachineDefinition<S, E, C> definition,
                                 ConcurrentHashMap<String, MachineInstance<S, C>> instances) {
        this.definition = definition;
        this.instances = instances;
    }

    static <S, E, C> InMemoryStateMachine<S, E, C> inMemoryStateMachine(StateMachineDefinition<S, E, C> definition) {
        return inMemoryStateMachine(definition, new ConcurrentHashMap<>());
    }

    /// Package-private seam (ruling C-AU3-T1-SEAM): a test supplies the instance map, so a race can be forced at the
    /// map without reflection. No public overload: the map is the machine's private state.
    static <S, E, C> InMemoryStateMachine<S, E, C> inMemoryStateMachine(StateMachineDefinition<S, E, C> definition,
                                                                        ConcurrentHashMap<String, MachineInstance<S, C>> instances) {
        return new InMemoryStateMachine<>(definition, instances);
    }

    @Override
    public Promise<StateInfo<S>> create(String machineId, C context) {
        var instance = MachineInstance.machineInstance(StateInfo.stateInfo(machineId, definition.initialState()), context);

        return option(instances.putIfAbsent(machineId, instance)).map(existing -> alreadyStartedError(machineId, existing))
                     .or(() -> Promise.success(instance.stateInfo));
    }

    private Promise<StateInfo<S>> alreadyStartedError(String machineId, MachineInstance<S, C> existing) {
        return StateMachineError.alreadyStarted(machineId,
                                                existing.stateInfo.currentState().toString())
                                .promise();
    }

    @Override
    public Promise<StateInfo<S>> send(String machineId, E event) {
        return getInstanceOrFail(machineId).flatMap(instance -> processEvent(instance, event));
    }

    private Promise<StateInfo<S>> processEvent(MachineInstance<S, C> instance, E event) {
        var currentState = instance.stateInfo.currentState();
        var transitionResult = definition.findTransition(currentState, event)
                                         .toResult(StateMachineError.eventNotHandled(currentState.toString(),
                                                                                     event.toString()));

        return transitionResult.async()
                               .flatMap(transition -> executeTransition(instance, transition));
    }

    private Promise<StateInfo<S>> executeTransition(MachineInstance<S, C> instance, Transition<S, E, C> transition) {
        var context = TransitionContext.transitionContext(instance.stateInfo.machineId(),
                                                          transition.fromState(),
                                                          transition.toState(),
                                                          transition.event(),
                                                          instance.userContext);

        if (!transition.isAllowed(context)) {
            return invalidTransitionError(transition);
        }

        var isSelfTransition = transition.fromState().equals(transition.toState());
        Function<TransitionContext<S, E, C>, Promise<Unit>> noop = _ -> Promise.success(unit());
        var exitAction = isSelfTransition
                         ? noop
                         : definition.exitAction(transition.fromState()).or(noop);
        var entryAction = isSelfTransition
                          ? noop
                          : definition.entryAction(transition.toState()).or(noop);

        return exitAction.apply(context)
                         .flatMap(_ -> transition.executeAction(context))
                         .flatMap(_ -> entryAction.apply(context))
                         .flatMap(_ -> recordTransition(instance,
                                                        transition.toState()));
    }

    private Promise<StateInfo<S>> invalidTransitionError(Transition<S, E, C> transition) {
        var error = StateMachineError.invalidTransition(transition.fromState().toString(),
                                                        transition.toState().toString(),
                                                        transition.event().toString());

        return error.promise();
    }

    private Promise<StateInfo<S>> recordTransition(MachineInstance<S, C> read, S newState) {
        return swap(read, MachineInstance.machineInstance(read.stateInfo.transitionTo(newState), read.userContext)).async();
    }

    /// The only write of an existing instance (ruling T1): replaces `read` with `next` only while the map still holds the
    /// very instance the step read, compared by identity (R-ABA). Records compare by value, so an `equals` swap would let
    /// a stale step win against a reset landing in the same clock tick. A lost swap records nothing: the instance gone
    /// is [StateMachineError.NotStarted]; any other instance in its place is [StateMachineError.ConcurrentTransition].
    private Result<StateInfo<S>> swap(MachineInstance<S, C> read, MachineInstance<S, C> next) {
        var machineId = read.stateInfo.machineId();

        return option(instances.compute(machineId, (_, current) -> swapIfRead(current, read, next)))
                     .toResult(StateMachineError.notStarted(machineId))
                     .filter(StateMachineError.concurrentTransition(machineId), stored -> stored == next)
                     .map(MachineInstance::stateInfo);
    }

    /// The `compute` remapping: `current` is null when the instance is gone, and returning it keeps the key absent.
    @NullReturn
    private static <S, C> MachineInstance<S, C> swapIfRead(MachineInstance<S, C> current,
                                                           MachineInstance<S, C> read,
                                                           MachineInstance<S, C> next) {
        return current == read
               ? next
               : current;
    }

    @Override
    public Promise<Option<StateInfo<S>>> getState(String machineId) {
        return Promise.success(option(instances.get(machineId)).map(i -> i.stateInfo));
    }

    @Override
    public Promise<Boolean> exists(String machineId) {
        return Promise.success(instances.containsKey(machineId));
    }

    @Override
    public Promise<Boolean> isComplete(String machineId) {
        return getState(machineId).map(this::checkComplete);
    }

    private boolean checkComplete(Option<StateInfo<S>> opt) {
        return opt.map(info -> definition.isFinalState(info.currentState()))
                  .or(false);
    }

    @Override
    public Promise<Set<E>> getAvailableEvents(String machineId) {
        return getState(machineId).map(this::eventsForState);
    }

    private Set<E> eventsForState(Option<StateInfo<S>> opt) {
        return opt.map(info -> definition.getEventsFrom(info.currentState()))
                  .or(Set.of());
    }

    @Override
    public Promise<StateInfo<S>> reset(String machineId) {
        return getInstanceOrFail(machineId).flatMap(this::resetInstance);
    }

    private Promise<StateInfo<S>> resetInstance(MachineInstance<S, C> read) {
        var initial = StateInfo.stateInfo(read.stateInfo.machineId(), definition.initialState());

        return swap(read, MachineInstance.machineInstance(initial, read.userContext)).async();
    }

    @Override
    public Promise<Boolean> delete(String machineId) {
        return Promise.success(option(instances.remove(machineId)).isPresent());
    }

    @Override
    public Promise<List<String>> listInstances() {
        return Promise.success(List.copyOf(instances.keySet()));
    }

    @Override
    public StateMachineDefinition<S, E, C> getDefinition() {
        return definition;
    }

    private Promise<MachineInstance<S, C>> getInstanceOrFail(String machineId) {
        return option(instances.get(machineId)).toResult(StateMachineError.notStarted(machineId))
                     .async();
    }

    /// One stored instance. Package-private for the test seam only; a swap compares it by identity, never by `equals`.
    record MachineInstance<S, C>(StateInfo<S> stateInfo, C userContext) {
        static <S, C> MachineInstance<S, C> machineInstance(StateInfo<S> stateInfo, C userContext) {
            return new MachineInstance<>(stateInfo, userContext);
        }
    }
}
