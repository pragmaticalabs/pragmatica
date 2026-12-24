package external;
public final class HeadersServiceTerraFactory implements org.pragmatica.terra.TerraFactory<HeadersService> {
public String artifact() { return "test:app-headers-service:1"; }
public Class<HeadersService> sliceType() { return HeadersService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<HeadersService> create(org.pragmatica.terra.TerraContext ctx) {
return HeadersServiceFactory.headersService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(HeadersService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
