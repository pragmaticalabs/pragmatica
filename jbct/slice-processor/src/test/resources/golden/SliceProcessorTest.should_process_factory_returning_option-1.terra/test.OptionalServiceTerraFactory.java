package test;
public final class OptionalServiceTerraFactory implements org.pragmatica.terra.TerraFactory<OptionalService> {
public String artifact() { return "test:app-optional-service:1"; }
public Class<OptionalService> sliceType() { return OptionalService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<OptionalService> create(org.pragmatica.terra.TerraContext ctx) {
return OptionalServiceFactory.optionalService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(OptionalService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
