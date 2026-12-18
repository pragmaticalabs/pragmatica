package test;
public final class ProfileServiceTerraFactory implements org.pragmatica.terra.TerraFactory<ProfileService> {
public String artifact() { return "test:app-profile-service:1"; }
public Class<ProfileService> sliceType() { return ProfileService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<ProfileService> create(org.pragmatica.terra.TerraContext ctx) {
return ProfileServiceFactory.profileService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(ProfileService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
