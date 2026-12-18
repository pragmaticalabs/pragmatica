package test;
public final class OrderSinkTerraFactory implements org.pragmatica.terra.TerraFactory<OrderSink> {
public String artifact() { return "test:app-order-sink:1"; }
public Class<OrderSink> sliceType() { return OrderSink.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<OrderSink> create(org.pragmatica.terra.TerraContext ctx) {
return OrderSinkFactory.orderSink(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(OrderSink slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
ctx.subscribe(test.topics.Topics.ORDER_EVENTS, event -> slice.onOrder(event).mapToUnit())
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
