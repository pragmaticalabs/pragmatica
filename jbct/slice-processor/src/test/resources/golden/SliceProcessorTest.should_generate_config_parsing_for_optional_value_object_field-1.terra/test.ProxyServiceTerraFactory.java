package test;
public final class ProxyServiceTerraFactory implements org.pragmatica.terra.TerraFactory<ProxyService> {
public String artifact() { return "test:app-proxy-service:1"; }
public Class<ProxyService> sliceType() { return ProxyService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<ProxyService> create(org.pragmatica.terra.TerraContext ctx) {
return ProxyServiceFactory.proxyService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(ProxyService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
