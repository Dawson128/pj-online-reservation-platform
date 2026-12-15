package cn.edu.campus.security;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ApiAccessRuleTest {
    @Test void legacySingleActionRemainsSupported() {
        var rule=new ApiAccessRule("G4","GET","/api/m1/claims","resource:trace");
        assertEquals(List.of("resource:trace"),rule.actions());
        assertEquals("resource:trace",rule.action());
    }

    @Test void anyOfKeepsAllActionsAndDeduplicates() {
        var rule=ApiAccessRule.anyOf("G4","GET","/api/m1/claims","resource:trace","audit:read","resource:trace");
        assertEquals(List.of("resource:trace","audit:read"),rule.actions());
        assertThrows(IllegalStateException.class,rule::action);
    }

    @Test void actionCollectionIsDefensivelyCopied() {
        var input=new ArrayList<>(List.of("resource:trace","audit:read"));
        var rule=new ApiAccessRule("G4","GET","/api/m1/claims",input);
        input.clear();
        assertEquals(2,rule.actions().size());
        assertThrows(UnsupportedOperationException.class,()->rule.actions().clear());
    }

    @Test void emptyBlankAndNullActionsAreRejected() {
        assertThrows(IllegalArgumentException.class,()->ApiAccessRule.anyOf("G4","GET","/api/m1/claims"));
        assertThrows(IllegalArgumentException.class,()->ApiAccessRule.anyOf("G4","GET","/api/m1/claims"," "));
        assertThrows(IllegalArgumentException.class,()->ApiAccessRule.anyOf("G4","GET","/api/m1/claims","resource:trace",null));
        assertThrows(IllegalArgumentException.class,()->ApiAccessRule.anyOf("G4","GET","/api/m1/claims",(String[])null));
        assertThrows(IllegalArgumentException.class,()->new ApiAccessRule("G4","GET","/api/m1/claims",(String)null));
    }

    @Test void anyOfDoesNotAllowForeignPathsOrUnsupportedMethods() {
        assertThrows(IllegalArgumentException.class,()->ApiAccessRule.anyOf("G4","GET","/api/m3/claims","audit:read"));
        assertThrows(IllegalArgumentException.class,()->ApiAccessRule.anyOf("G4","TRACE","/api/m1/claims","audit:read"));
    }

    @Test void multipleActionsDoNotPermitDuplicateRouteRegistrations() {
        var first=new ApiAccessRule("G4","GET","/api/m1/claims","resource:trace");
        var second=ApiAccessRule.anyOf("G4","GET","/api/m1/claims","resource:trace","audit:read");
        assertThrows(IllegalArgumentException.class,()->CampusHttpSecurity.routes(List.of(first,second),"/api/m1/"));
        assertThrows(IllegalArgumentException.class,()->CampusHttpSecurity.routes(List.of(second),"/api/m3/"));
        var write=new ApiAccessRule("G4","POST","/api/m1/claims","room:manage");
        assertEquals(2,CampusHttpSecurity.routes(List.of(second,write),"/api/m1/").size());
    }
}
