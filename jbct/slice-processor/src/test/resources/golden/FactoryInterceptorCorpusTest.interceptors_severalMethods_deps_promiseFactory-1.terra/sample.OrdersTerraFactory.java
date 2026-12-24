package sample;
public final class OrdersTerraFactory implements org.pragmatica.terra.TerraFactory<Orders> {
public String artifact() { return "test:app-orders:1"; }
public Class<Orders> sliceType() { return Orders.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(sample.dep.Stock.class); }
public org.pragmatica.lang.Promise<Orders> create(org.pragmatica.terra.TerraContext ctx) {
return OrdersFactory.orders(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(Orders slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
