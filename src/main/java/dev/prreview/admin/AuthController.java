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
        boolean operator=authentication.getAuthorities().stream().anyMatch(role->role.getAuthority().equals("ROLE_OPERATOR"));
        return Map.of("username",authentication.getName(),
            "operator",operator,
            "selfManaged",account!=null,"mustChangePassword",account!=null && account.mustChangePassword(),
            "admin",authentication.getAuthorities().stream().anyMatch(role->role.getAuthority().equals("ROLE_ADMIN")),
            "team",account==null?operator:account.team(),"spaceName",account==null?"":account.spaceName());
    }
}
