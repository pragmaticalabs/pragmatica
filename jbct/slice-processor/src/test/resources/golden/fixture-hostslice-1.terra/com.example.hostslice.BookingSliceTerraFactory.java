package com.example.hostslice;
public final class BookingSliceTerraFactory implements org.pragmatica.terra.TerraFactory<BookingSlice> {
public String artifact() { return "test:app-booking-slice:1"; }
public Class<BookingSlice> sliceType() { return BookingSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(com.example.injectedslice.QuoteSlice.class); }
public org.pragmatica.lang.Promise<BookingSlice> create(org.pragmatica.terra.TerraContext ctx) {
return BookingSliceFactory.bookingSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(BookingSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
