package cn.edu.campus.maintenance.g6;

import jakarta.mail.*;
import jakarta.mail.internet.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.smtp.SMTPTransport;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component @Profile("!shell")
class MailDelivery {
    private final Session session;
    private final String user,password,from,base;
    private final int port;
    private final String host;
    MailDelivery(Environment env){
        host=env.getProperty("SMTP_HOST","127.0.0.1");
        port=env.getProperty("SMTP_PORT",Integer.class,1025);
        user=env.getProperty("SMTP_USERNAME","");
        password=env.getProperty("SMTP_PASSWORD","");
        from=env.getProperty("SMTP_FROM","notifications@campus.example");
        base=env.getProperty("PUBLIC_BASE_URL","http://localhost:5173").replaceAll("/+$","");
        var props=new Properties();
        props.setProperty("mail.smtp.connectiontimeout","2000");
        props.setProperty("mail.smtp.timeout","5000");
        props.setProperty("mail.smtp.writetimeout","5000");
        props.setProperty("mail.smtp.quitwait","false");
        boolean tls=env.getProperty("SMTP_STARTTLS",Boolean.class,!user.isBlank());
        props.setProperty("mail.smtp.starttls.enable",String.valueOf(tls));
        props.setProperty("mail.smtp.starttls.required",String.valueOf(tls));
        props.setProperty("mail.smtp.ssl.checkserveridentity","true");
        props.setProperty("mail.smtp.auth",String.valueOf(!user.isBlank()));
        session=Session.getInstance(props);
    }

    static String subject(String type){
        return switch(type){
            case "ReservationReminderEarly" -> "预约即将开始，请签到";
            case "ReservationReminderLate" -> "签到即将截止";
            case "ReservationCancelled" -> "预约已取消";
            case "AppealDecided" -> "申诉审核结果";
            case "ViolationCorrected" -> "违约记录已冲正";
            default -> "校园资源服务通知";
        };
    }

    private static String time(JsonNode value){
        return DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai")).format(Instant.parse(value.asString()));
    }

    String body(JsonNode event){
        var p=event.get("payload");
        var type=event.get("eventType").asString();
        var id=event.get("aggregate").get("id").asString();
        String url=base+"/study/reservations/"+id;
        String details="";
        if(type.startsWith("Reservation")){
            details=p.get("roomName").asString()+"，座位 "+p.get("seatCode").asString()+"\n北京时间 "+
                    time(p.get("start"))+" 至 "+time(p.get("end"))+"\n";
        }
        details+=switch(type){
            case "ReservationReminderEarly","ReservationReminderLate" ->
                    (type.endsWith("Late")?"签到窗口最后 5 分钟，":"")+"请在 "+time(p.get("deadline"))+" 前签到。\n签到入口 "+url+"/checkin";
            case "ReservationCancelled" -> switch(p.get("status").asString()){
                case "CANCELLED_SYSTEM" -> "系统取消，本次不计违约，请重新预约。";
                case "CANCELLED_NO_SHOW" -> "因逾期未签到，已记录一次违约。";
                default -> "你已取消本次预约。";
            }+"\n预约详情 "+url;
            case "AppealDecided" -> ("KEEP".equals(p.get("decision").asString())?"保留违约记录":"违约记录已冲正")+"\n"+base+"/study/violations";
            case "ViolationCorrected" -> "请查阅最新违约记录。\n"+base+"/study/violations";
            default -> "业务更新 "+type;
        };
        return details+"\n业务编号 "+id+"\n事件编号 "+event.get("eventId").asString()+"\n请以实时业务页面为准。";
    }

    // Check only the authorized envelope. Never send DATA or consume a delivery attempt.
    boolean acceptsEnvelope(String address){
        try(var transport=(SMTPTransport)session.getTransport("smtp")){
            var sender=new InternetAddress(from,true).getAddress();
            var recipient=new InternetAddress(address,true).getAddress();
            if(sender.matches("(?s).*[\r\n<>].*")||recipient.matches("(?s).*[\r\n<>].*"))return false;
            transport.connect(host,port,user.isBlank()?null:user,user.isBlank()?null:password);
            transport.issueCommand("MAIL FROM:<"+sender+">",250);
            int code=transport.simpleCommand("RCPT TO:<"+recipient+">");
            transport.issueCommand("RSET",250);
            return code==250||code==251;
        }catch(Exception ex){return false;}
    }

    String send(JsonNode event,UUID notification,String address){
        boolean sending=false,accepted=false;
        try(var transport=session.getTransport("smtp")){
            var msg=new MimeMessage(session);
            msg.setFrom(new InternetAddress(from,true));
            msg.setRecipient(Message.RecipientType.TO,new InternetAddress(address,true));
            msg.setSubject(subject(event.get("eventType").asString()),"UTF-8");
            msg.setText(body(event),StandardCharsets.UTF_8.name());
            msg.saveChanges();
            msg.setHeader("Message-ID","<"+notification+"@campus.example>");
            msg.setHeader("X-Event-ID",event.get("eventId").asString());
            try {transport.connect(host,port,user.isBlank()?null:user,user.isBlank()?null:password);}
            catch(MessagingException ex){return "ENVELOPE_FAILED";}
            sending=true;
            transport.sendMessage(msg,msg.getAllRecipients());
            accepted=true;
            return "ACCEPTED";
        }catch(SendFailedException ex){
            if(ex instanceof SMTPSendFailedException smtp){
                if(smtp.getCommand()!=null&&smtp.getCommand().startsWith("MAIL FROM:"))return "ENVELOPE_FAILED";
                return smtp.getReturnCode()<0?"UNKNOWN":"FAILED";
            }
            // Angus wraps a rejected RCPT in SendFailedException. Never infer recovery
            // from the envelope if DATA or the final acknowledgment failed.
            if(ex instanceof SMTPAddressFailedException||ex.getNextException() instanceof SMTPAddressFailedException)
                return "ENVELOPE_FAILED";
            return "FAILED";
        }catch(Exception ex){return accepted?"ACCEPTED":sending?"UNKNOWN":"FAILED";}
    }
}
