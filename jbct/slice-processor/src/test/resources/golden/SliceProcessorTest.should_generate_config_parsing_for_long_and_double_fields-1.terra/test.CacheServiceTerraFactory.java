package test;
public final class CacheServiceTerraFactory implements org.pragmatica.terra.TerraFactory<CacheService> {
public String artifact() { return "test:app-cache-service:1"; }
public Class<CacheService> sliceType() { return CacheService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<CacheService> create(org.pragmatica.terra.TerraContext ctx) {
return CacheServiceFactory.cacheService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(CacheService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
