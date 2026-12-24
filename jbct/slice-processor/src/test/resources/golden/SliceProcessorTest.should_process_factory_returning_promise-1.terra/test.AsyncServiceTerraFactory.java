package test;
public final class AsyncServiceTerraFactory implements org.pragmatica.terra.TerraFactory<AsyncService> {
public String artifact() { return "test:app-async-service:1"; }
public Class<AsyncService> sliceType() { return AsyncService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<AsyncService> create(org.pragmatica.terra.TerraContext ctx) {
return AsyncServiceFactory.asyncService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(AsyncService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
