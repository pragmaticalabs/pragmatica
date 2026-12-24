package sample;
public final class EchoTerraFactory implements org.pragmatica.terra.TerraFactory<Echo> {
public String artifact() { return "test:app-echo:1"; }
public Class<Echo> sliceType() { return Echo.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(sample.dep.Stock.class); }
public org.pragmatica.lang.Promise<Echo> create(org.pragmatica.terra.TerraContext ctx) {
return EchoFactory.echo(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(Echo slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
