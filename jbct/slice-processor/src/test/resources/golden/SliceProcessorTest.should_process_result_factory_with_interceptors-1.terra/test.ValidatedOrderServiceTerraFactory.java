package test;
public final class ValidatedOrderServiceTerraFactory implements org.pragmatica.terra.TerraFactory<ValidatedOrderService> {
public String artifact() { return "test:app-validated-order-service:1"; }
public Class<ValidatedOrderService> sliceType() { return ValidatedOrderService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<ValidatedOrderService> create(org.pragmatica.terra.TerraContext ctx) {
return ValidatedOrderServiceFactory.validatedOrderService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(ValidatedOrderService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
