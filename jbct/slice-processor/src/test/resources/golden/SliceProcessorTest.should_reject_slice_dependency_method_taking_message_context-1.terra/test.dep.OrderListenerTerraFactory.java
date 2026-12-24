package test.dep;
public final class OrderListenerTerraFactory implements org.pragmatica.terra.TerraFactory<OrderListener> {
public String artifact() { return "test:app-order-listener:1"; }
public Class<OrderListener> sliceType() { return OrderListener.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<OrderListener> create(org.pragmatica.terra.TerraContext ctx) {
return OrderListenerFactory.orderListener(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(OrderListener slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
