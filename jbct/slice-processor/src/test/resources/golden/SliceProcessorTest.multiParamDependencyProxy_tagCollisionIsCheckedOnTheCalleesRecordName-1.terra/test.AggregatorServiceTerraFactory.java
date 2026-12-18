package test;
public final class AggregatorServiceTerraFactory implements org.pragmatica.terra.TerraFactory<AggregatorService> {
public String artifact() { return "test:app-aggregator-service:1"; }
public Class<AggregatorService> sliceType() { return AggregatorService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(external.SearchService.class); }
public org.pragmatica.lang.Promise<AggregatorService> create(org.pragmatica.terra.TerraContext ctx) {
return AggregatorServiceFactory.aggregatorService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(AggregatorService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
