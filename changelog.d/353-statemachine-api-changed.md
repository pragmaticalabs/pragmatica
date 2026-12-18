### Changed (2026-12-18 — #353: table-driven StateMachine API renames)
- **`StateMachine` accessors are bare nouns**: `getState` -> `state`, `getAvailableEvents` -> `availableEvents`, `getDefinition` -> `definition`; `StateMachineDefinition.getEventsFrom` -> `eventsFrom` (`getTargetStatesFrom` is unchanged).
- The transition guard is a `Predicate<TransitionContext<S, E, C>>` (was `Function<..., Boolean>`) in `Transition.transitionGuarded`, `Transition.transitionFull` and the `guard` record component; lambdas compile unchanged.
- `StateMachineDefinition.findTransition` takes the machine id and user context and consults guards.
- `StateMachineError.InvalidTransition` and its factory are removed: with guards falling through, nothing produces it.
