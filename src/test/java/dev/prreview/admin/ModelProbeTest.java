package dev.prreview.admin;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class ModelProbeTest {
    @Test void distinguishesAuthModelAndEndpointAndNeverEchoesResponseSecrets() {
        var probe=new ModelProbe(new ObjectMapper());
        assertEquals("AUTHENTICATION_FAILED",probe.classify(401,"sensitive").code());
        assertEquals("ENDPOINT_NOT_FOUND",probe.classify(404,"html").code());
        assertEquals("MODEL_NOT_FOUND",probe.classify(404,"{\"error\":{\"code\":\"model_not_found\",\"message\":\"sensitive\"}}").code());
        assertEquals("INVALID_RESPONSE",probe.classify(200,"{}").code());
        assertTrue(probe.classify(200,"{\"choices\":[{\"message\":{\"content\":\"OK\"}}]}").ok());
        assertFalse(probe.classify(500,"sensitive").toString().contains("sensitive"));
    }
}
