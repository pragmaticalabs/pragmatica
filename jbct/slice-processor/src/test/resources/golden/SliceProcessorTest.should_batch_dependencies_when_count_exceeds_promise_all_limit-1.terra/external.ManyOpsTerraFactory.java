package external;
public final class ManyOpsTerraFactory implements org.pragmatica.terra.TerraFactory<ManyOps> {
public String artifact() { return "test:app-many-ops:1"; }
public Class<ManyOps> sliceType() { return ManyOps.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<ManyOps> create(org.pragmatica.terra.TerraContext ctx) {
return ManyOpsFactory.manyOps(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(ManyOps slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
