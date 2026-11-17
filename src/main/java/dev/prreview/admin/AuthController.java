package dev.prreview.admin;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.util.Map;

@Controller
public class AuthController {
    @GetMapping({"/login","/admin","/admin/"})
    String shell() { return "forward:/index.html"; }
    @GetMapping("/api/auth/csrf") @ResponseBody
    Map<String,String> csrf(CsrfToken csrf) { return Map.of("token",csrf.getToken(),"headerName",csrf.getHeaderName()); }
    @GetMapping("/api/auth/session") @ResponseBody
    Map<String,String> session(Principal principal) { return Map.of("username",principal.getName()); }
}
