package sample;
public final class FlowTerraFactory implements org.pragmatica.terra.TerraFactory<Flow> {
public String artifact() { return "test:app-flow:1"; }
public Class<Flow> sliceType() { return Flow.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<Flow> create(org.pragmatica.terra.TerraContext ctx) {
return FlowFactory.flow(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(Flow slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
ctx.step("listener", sample.Flow.Listener.class).flatMap(step -> ctx.subscribe("events", java.lang.String.class, event -> step.receive(event).mapToUnit()))
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
