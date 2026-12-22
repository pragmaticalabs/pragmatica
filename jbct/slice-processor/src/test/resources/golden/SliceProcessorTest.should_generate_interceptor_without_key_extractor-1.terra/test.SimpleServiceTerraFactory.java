package test;
public final class SimpleServiceTerraFactory implements org.pragmatica.terra.TerraFactory<SimpleService> {
public String artifact() { return "test:app-simple-service:1"; }
public Class<SimpleService> sliceType() { return SimpleService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<SimpleService> create(org.pragmatica.terra.TerraContext ctx) {
return SimpleServiceFactory.simpleService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(SimpleService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
