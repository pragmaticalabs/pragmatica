package test;
public final class GatewayServiceTerraFactory implements org.pragmatica.terra.TerraFactory<GatewayService> {
public String artifact() { return "test:app-gateway-service:1"; }
public Class<GatewayService> sliceType() { return GatewayService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<GatewayService> create(org.pragmatica.terra.TerraContext ctx) {
return GatewayServiceFactory.gatewayService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(GatewayService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
