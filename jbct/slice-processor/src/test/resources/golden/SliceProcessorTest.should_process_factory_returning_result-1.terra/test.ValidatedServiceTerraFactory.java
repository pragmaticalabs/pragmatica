package test;
public final class ValidatedServiceTerraFactory implements org.pragmatica.terra.TerraFactory<ValidatedService> {
public String artifact() { return "test:app-validated-service:1"; }
public Class<ValidatedService> sliceType() { return ValidatedService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<ValidatedService> create(org.pragmatica.terra.TerraContext ctx) {
return ValidatedServiceFactory.validatedService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(ValidatedService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
