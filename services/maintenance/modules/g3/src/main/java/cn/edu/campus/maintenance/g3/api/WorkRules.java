package cn.edu.campus.maintenance.g3.api;

import cn.edu.campus.security.ApiAccessRule;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
@G3Enabled
class WorkRules {
    @Bean ApiAccessRule g3Create() { return new ApiAccessRule("G3","POST","/api/m3/work-orders","workorder:report"); }
    @Bean ApiAccessRule g3List() { return ApiAccessRule.anyOf("G3","GET","/api/m3/work-orders","workorder:read-own","workorder:read-assigned","workorder:read"); }
    @Bean ApiAccessRule g3Detail() { return ApiAccessRule.anyOf("G3","GET","/api/m3/work-orders/{id}","workorder:read-own","workorder:read-assigned","workorder:read"); }
    @Bean ApiAccessRule g3History() { return ApiAccessRule.anyOf("G3","GET","/api/m3/work-orders/{id}/history","workorder:read-own","workorder:read-assigned","workorder:read"); }
    @Bean ApiAccessRule g3Candidates() { return new ApiAccessRule("G3","GET","/api/m3/work-orders/{id}/assignee-candidates","workorder:assign"); }
    @Bean ApiAccessRule g3Cancel() { return new ApiAccessRule("G3","POST","/api/m3/work-orders/{id}/cancel","workorder:cancel"); }
    @Bean ApiAccessRule g3Close() { return new ApiAccessRule("G3","POST","/api/m3/work-orders/{id}/close","workorder:assign"); }
    @Bean ApiAccessRule g3Assign() { return new ApiAccessRule("G3","POST","/api/m3/work-orders/{id}/assign","workorder:assign"); }
    @Bean ApiAccessRule g3Start() { return new ApiAccessRule("G3","POST","/api/m3/work-orders/{id}/start","workorder:repair"); }
    @Bean ApiAccessRule g3Progress() { return new ApiAccessRule("G3","POST","/api/m3/work-orders/{id}/progress","workorder:repair"); }
    @Bean ApiAccessRule g3Complete() { return new ApiAccessRule("G3","POST","/api/m3/work-orders/{id}/complete","workorder:repair"); }
    @Bean ApiAccessRule g3Acceptance() { return new ApiAccessRule("G3","POST","/api/m3/work-orders/{id}/acceptance","workorder:accept"); }
    @Bean ApiAccessRule g3Evaluation() { return new ApiAccessRule("G3","POST","/api/m3/work-orders/{id}/evaluation","workorder:evaluate"); }
    @Bean ApiAccessRule g3Operations() { return ApiAccessRule.anyOf("G3","GET","/api/m3/admin/operations","notification:read","operation:read"); }
    @Bean ApiAccessRule g3Operation() { return ApiAccessRule.anyOf("G3","GET","/api/m3/operations/{id}","notification:read","operation:read","workorder:repair","workorder:accept"); }
    @Bean ApiAccessRule g3OperationRetry() { return ApiAccessRule.anyOf("G3","POST","/api/m3/admin/operations/{id}/retry","notification:retry","operation:recover"); }
    @Bean ApiAccessRule g3Metrics() { return ApiAccessRule.anyOf("G3","GET","/api/m3/admin/metrics","operation:read","notification:read"); }
}
