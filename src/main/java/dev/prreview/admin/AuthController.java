package dev.prreview.admin;
import dev.prreview.account.AccountPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.Authentication;
import java.util.Map;

@Controller
public class AuthController {
    @GetMapping({"/login","/admin","/admin/"})
    String shell() { return "forward:/index.html"; }
    @GetMapping("/api/auth/csrf") @ResponseBody
    Map<String,String> csrf(CsrfToken csrf) { return Map.of("token",csrf.getToken(),"headerName",csrf.getHeaderName()); }
    @GetMapping("/api/auth/session") @ResponseBody
    Map<String,Object> session(Authentication authentication) {
        var account=authentication.getPrincipal() instanceof AccountPrincipal registered?registered:null;
        return Map.of("username",authentication.getName(),
            "selfManaged",account!=null,"mustChangePassword",account!=null && account.mustChangePassword(),
            "admin",authentication.getAuthorities().stream().anyMatch(role->role.getAuthority().equals("ROLE_ADMIN")),
            "team",account!=null && account.team(),"spaceName",account==null?"":account.spaceName());
    }
}
