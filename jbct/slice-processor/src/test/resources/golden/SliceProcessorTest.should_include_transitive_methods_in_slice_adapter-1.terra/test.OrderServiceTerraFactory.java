package test;
public final class OrderServiceTerraFactory implements org.pragmatica.terra.TerraFactory<OrderService> {
public String artifact() { return "test:app-order-service:1"; }
public Class<OrderService> sliceType() { return OrderService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<OrderService> create(org.pragmatica.terra.TerraContext ctx) {
return OrderServiceFactory.orderService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(OrderService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
ctx.step("listener", test.steps.OrderListener.class).flatMap(step -> ctx.subscribe("messaging.order-events", test.dto.OrderEvent.class, event -> step.onOrderPlaced(event).mapToUnit()))
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
