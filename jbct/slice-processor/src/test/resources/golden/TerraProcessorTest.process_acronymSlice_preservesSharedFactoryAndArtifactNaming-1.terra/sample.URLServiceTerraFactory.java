package sample;
public final class URLServiceTerraFactory implements org.pragmatica.terra.TerraFactory<URLService> {
public String artifact() { return "test:app-u-r-l-service:1"; }
public Class<URLService> sliceType() { return URLService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<URLService> create(org.pragmatica.terra.TerraContext ctx) {
return URLServiceFactory.urlService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(URLService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
