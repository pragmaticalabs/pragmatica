package test;
public final class CorsServiceTerraFactory implements org.pragmatica.terra.TerraFactory<CorsService> {
public String artifact() { return "test:app-cors-service:1"; }
public Class<CorsService> sliceType() { return CorsService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<CorsService> create(org.pragmatica.terra.TerraContext ctx) {
return CorsServiceFactory.corsService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(CorsService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
