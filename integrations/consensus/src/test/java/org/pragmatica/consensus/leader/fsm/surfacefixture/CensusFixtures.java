package org.pragmatica.consensus.leader.fsm.surfacefixture;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

/// rv-3846r6: the memo's positive controls (P1-P7, each its own public class) and negative controls (N1, memo; N2-N4, review).
final class FixtureCtx { public static final class Inbound { public void submit(Object e) {} } }
record FixtureState(int x) {}
final class CensusFixtures {}
