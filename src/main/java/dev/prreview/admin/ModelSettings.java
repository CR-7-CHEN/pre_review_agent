package dev.prreview.admin;
import java.net.URI;
public record ModelSettings(String baseUrl,String modelId,String apiKey) {
    public String origin() { var uri=URI.create(baseUrl); return uri.getScheme()+"://"+uri.getRawAuthority(); }
    public String endpointPath() {
        String path=URI.create(baseUrl).getPath().replaceAll("/+$","");
        return (path.isEmpty()?"/v1":path)+"/chat/completions";
    }
    @Override public String toString() { return "ModelSettings[redacted]"; }
}
