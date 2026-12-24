package test;
public final class OrderRepositoryTerraFactory implements org.pragmatica.terra.TerraFactory<OrderRepository> {
public String artifact() { return "test:app-order-repository:1"; }
public Class<OrderRepository> sliceType() { return OrderRepository.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(external.InventoryService.class); }
public org.pragmatica.lang.Promise<OrderRepository> create(org.pragmatica.terra.TerraContext ctx) {
return OrderRepositoryFactory.orderRepository(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(OrderRepository slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
