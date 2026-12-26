package upload;
public final class UploadServiceTerraFactory implements org.pragmatica.terra.TerraFactory<UploadService> {
public String artifact() { return "test:app-upload-service:1"; }
public Class<UploadService> sliceType() { return UploadService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<UploadService> create(org.pragmatica.terra.TerraContext ctx) {
return UploadServiceFactory.uploadService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(UploadService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}
