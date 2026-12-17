package cn.edu.campus.reservation.g1.http;

import cn.edu.campus.security.ApiAccessRule;
import org.springframework.context.annotation.*;

@Configuration
@Profile("!shell")
class ReservationAccess {
    @Bean ApiAccessRule g1P1(){return ApiAccessRule.anyOf("G1","GET","/api/m1/rooms","room:read");}
    @Bean ApiAccessRule g1P2(){return ApiAccessRule.anyOf("G1","GET","/api/m1/seats","room:read");}
    @Bean ApiAccessRule g1P3(){return ApiAccessRule.anyOf("G1","POST","/api/m1/reservations","reservation:create");}
    @Bean ApiAccessRule g1P4(){return ApiAccessRule.anyOf("G1","GET","/api/m1/reservations","reservation:read-own","statistics:read");}
    @Bean ApiAccessRule g1P5(){return ApiAccessRule.anyOf("G1","GET","/api/m1/reservations/{id}","reservation:read-own","statistics:read");}
    @Bean ApiAccessRule g1P6(){return ApiAccessRule.anyOf("G1","POST","/api/m1/reservations/{id}/cancel","reservation:cancel");}
    @Bean ApiAccessRule g1P7(){return ApiAccessRule.anyOf("G1","POST","/api/m1/reservations/{id}/check-in","reservation:checkin");}
    @Bean ApiAccessRule g1P8(){return ApiAccessRule.sessionOnly("G1","GET","/api/m1/rooms/{id}/display-code");}
    @Bean ApiAccessRule g1P9(){return ApiAccessRule.anyOf("G1","GET","/api/m1/violations","violation:read-own","violation:read");}
    @Bean ApiAccessRule g1P10(){return ApiAccessRule.anyOf("G1","POST","/api/m1/violations/{id}/appeals","violation:appeal");}
    @Bean ApiAccessRule g1P11(){return ApiAccessRule.anyOf("G1","GET","/api/m1/admin/appeals","violation:review");}
    @Bean ApiAccessRule g1P12(){return ApiAccessRule.anyOf("G1","GET","/api/m1/appeals/{id}","violation:read-own","violation:review");}
    @Bean ApiAccessRule g1P13(){return ApiAccessRule.anyOf("G1","POST","/api/m1/admin/appeals/{id}/decision","violation:review");}
    @Bean ApiAccessRule g1P14(){return ApiAccessRule.anyOf("G1","POST","/api/m1/admin/violations/{id}/correct","violation:correct");}
    @Bean ApiAccessRule g1P15(){return ApiAccessRule.anyOf("G1","GET","/api/m1/statistics","statistics:read");}
    @Bean ApiAccessRule g1P16(){return ApiAccessRule.sessionOnly("G1","GET","/api/m1/reservation-rules");}
    @Bean ApiAccessRule g1P17(){return ApiAccessRule.anyOf("G1","GET","/api/m1/statistics/rooms","statistics:read");}
    @Bean ApiAccessRule g1P18(){return ApiAccessRule.anyOf("G1","GET","/api/m1/statistics/basis","statistics:read");}
    @Bean ApiAccessRule m1Operation(){return ApiAccessRule.sessionOnly("G1","GET","/api/m1/operations/{id}");}
    @Bean ApiAccessRule m1Operations(){return ApiAccessRule.anyOf("G1","GET","/api/m1/admin/operations","operation:read");}
    @Bean ApiAccessRule m1Metrics(){return ApiAccessRule.anyOf("G1","GET","/api/m1/admin/metrics","operation:read");}
    @Bean ApiAccessRule m1Retry(){return ApiAccessRule.anyOf("G1","POST","/api/m1/admin/operations/{id}/retry","operation:recover");}
}
