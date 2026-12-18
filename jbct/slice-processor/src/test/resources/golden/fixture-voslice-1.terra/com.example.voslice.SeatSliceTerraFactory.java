package com.example.voslice;
public final class SeatSliceTerraFactory implements org.pragmatica.terra.TerraFactory<SeatSlice> {
public String artifact() { return "test:app-seat-slice:1"; }
public Class<SeatSlice> sliceType() { return SeatSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<SeatSlice> create(org.pragmatica.terra.TerraContext ctx) {
return SeatSliceFactory.seatSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(SeatSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
