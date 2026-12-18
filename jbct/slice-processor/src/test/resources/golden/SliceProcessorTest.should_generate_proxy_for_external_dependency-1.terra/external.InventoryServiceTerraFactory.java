package external;
public final class InventoryServiceTerraFactory implements org.pragmatica.terra.TerraFactory<InventoryService> {
public String artifact() { return "test:app-inventory-service:1"; }
public Class<InventoryService> sliceType() { return InventoryService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<InventoryService> create(org.pragmatica.terra.TerraContext ctx) {
return InventoryServiceFactory.inventoryService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(InventoryService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
