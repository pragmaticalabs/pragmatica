package external;
public final class SearchServiceTerraFactory implements org.pragmatica.terra.TerraFactory<SearchService> {
public String artifact() { return "test:app-search-service:1"; }
public Class<SearchService> sliceType() { return SearchService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<SearchService> create(org.pragmatica.terra.TerraContext ctx) {
return SearchServiceFactory.searchService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(SearchService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
