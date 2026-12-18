package sample;
public final class KeyedTerraFactory implements org.pragmatica.terra.TerraFactory<Keyed> {
public String artifact() { return "test:app-keyed:1"; }
public Class<Keyed> sliceType() { return Keyed.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<Keyed> create(org.pragmatica.terra.TerraContext ctx) {
return KeyedFactory.keyed(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(Keyed slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
