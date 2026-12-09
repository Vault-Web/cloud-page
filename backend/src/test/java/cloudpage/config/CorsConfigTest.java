package cloudpage.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CorsConfigTest {
  private static final String SHARE_ORIGIN = "https://links.example.org";

  @Test
  void allowsTheConfiguredHttpsOriginToWriteThroughAnHttpProxy() throws Exception {
    var request = new MockHttpServletRequest("OPTIONS", "/api/public/secure-sends/example/file");
    request.addHeader("Origin", SHARE_ORIGIN);
    request.addHeader("Access-Control-Request-Method", "PUT");
    request.addHeader("Access-Control-Request-Headers", "If-Match, X-Secure-Send-Password");
    var response = new MockHttpServletResponse();
    new CorsConfig().corsFilter(SHARE_ORIGIN).doFilter(request, response, new MockFilterChain());

    assertEquals(200, response.getStatus());
    assertEquals(SHARE_ORIGIN, response.getHeader("Access-Control-Allow-Origin"));
    assertNull(response.getHeader("Access-Control-Allow-Credentials"));
  }

  @Test
  void shareOriginDoesNotGrantCorsAccessToTheOwnerApi() throws Exception {
    var request = new MockHttpServletRequest("GET", "/api/secure-sends");
    request.addHeader("Origin", SHARE_ORIGIN);
    var response = new MockHttpServletResponse();
    new CorsConfig().corsFilter(SHARE_ORIGIN).doFilter(request, response, new MockFilterChain());

    assertEquals(403, response.getStatus());
    assertNull(response.getHeader("Access-Control-Allow-Origin"));
  }
}
