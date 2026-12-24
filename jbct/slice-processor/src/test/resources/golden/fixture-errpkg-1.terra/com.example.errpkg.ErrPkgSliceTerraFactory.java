package com.example.errpkg;
public final class ErrPkgSliceTerraFactory implements org.pragmatica.terra.TerraFactory<ErrPkgSlice> {
public String artifact() { return "test:app-err-pkg-slice:1"; }
public Class<ErrPkgSlice> sliceType() { return ErrPkgSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<ErrPkgSlice> create(org.pragmatica.terra.TerraContext ctx) {
return ErrPkgSliceFactory.errPkgSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(ErrPkgSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
