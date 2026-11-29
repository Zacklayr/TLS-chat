package kz.zacklayr.tlschat;

import com.sun.net.httpserver.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.*;

/** Protected HTTP API for company structure, proposals and helpdesk tickets. */
public final class CorporateApi implements HttpHandler {
    private final CorporateRepository repo;
    public CorporateApi(CorporateRepository repo){this.repo=repo;}
    @Override public void handle(HttpExchange e)throws IOException{
        try{String token=bearer(e);ChatRepository.Session session=repo.session(token);if(session==null){json(e,401,"{\"error\":\"Login required\"}");return;}String path=e.getRequestURI().getPath().substring("/api/corporate".length());String method=e.getRequestMethod();String body=new String(e.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);ChatRepository.UserAccount user=repo.user(token);boolean admin="ADMIN".equals(session.role())||"REGISTRAR".equals(session.role());
            boolean canReview=admin||(user!=null&&(repo.permission(user,"ceo")||repo.permission(user,"department_lead")));boolean canTickets=admin||(user!=null&&(repo.permission(user,"support_agent")||repo.permission(user,"support_lead")||repo.permission(user,"ceo")));
            if("/me".equals(path)){json(e,200,"{\"username\":"+q(session.username())+",\"role\":"+q(session.role())+",\"canManageUnits\":"+admin+",\"canReviewProposals\":"+canReview+",\"canManageTickets\":"+canTickets+"}");return;}
            if("/units".equals(path)){if("GET".equals(method)){json(e,200,array(repo.units()));return;}if(!admin)forbid(e);Map<String,String> x=repo.addUnit(v(body,"parentId"),v(body,"kind"),v(body,"name"),v(body,"leadUsername"),v(body,"leadPermission"));json(e,201,obj(x));return;}
            if("/members".equals(path)&&"POST".equals(method)){if(!admin)forbid(e);repo.member(v(body,"username"),v(body,"unitId"));json(e,200,"{\"username\":"+q(v(body,"username"))+",\"unitId\":"+q(v(body,"unitId"))+"}");return;}
            if("/proposals".equals(path)){if(user==null)forbid(e);if("GET".equals(method)){json(e,200,array(repo.proposals(user)));return;}if("POST".equals(method)){json(e,201,obj(repo.proposal(user.username(),v(body,"unitId"),v(body,"kind"),v(body,"title"),v(body,"description"))));return;}}
            if(path.startsWith("/proposals/")&&path.endsWith("/decision")&&"POST".equals(method)){if(user==null||!(repo.permission(user,"ceo")||repo.permission(user,"department_lead")))forbid(e);json(e,200,obj(repo.decide(path.substring(11,path.length()-9),v(body,"status"),v(body,"decisionNote"),user.username())));return;}
            if("/tickets".equals(path)){if(user==null)forbid(e);if("GET".equals(method)){json(e,200,array(repo.tickets(user)));return;}if("POST".equals(method)){json(e,201,obj(repo.ticket(user.username(),v(body,"title"),v(body,"description"))));return;}}
            if(path.startsWith("/tickets/")&&path.endsWith("/assignment")&&"POST".equals(method)){if(user==null||!(repo.permission(user,"support_agent")||repo.permission(user,"support_lead")||repo.permission(user,"ceo")))forbid(e);json(e,200,obj(repo.assign(path.substring(9,path.length()-11),v(body,"assignee"))));return;}
            if(path.startsWith("/tickets/")&&path.endsWith("/status")&&"POST".equals(method)){if(user==null||!(repo.permission(user,"support_agent")||repo.permission(user,"support_lead")||repo.permission(user,"ceo")))forbid(e);json(e,200,obj(repo.status(path.substring(9,path.length()-7),v(body,"status"))));return;}
            json(e,404,"{\"error\":\"Not found\"}");
        }catch(Forbidden x){json(e,403,"{\"error\":\"Forbidden\"}");}catch(IllegalArgumentException x){json(e,400,"{\"error\":"+q(x.getMessage())+"}");}catch(NoSuchElementException x){json(e,404,"{\"error\":"+q(x.getMessage())+"}");}catch(SQLException x){json(e,500,"{\"error\":\"Database error\"}");}finally{e.close();}}
    private static final class Forbidden extends RuntimeException{} private static void forbid(HttpExchange e){throw new Forbidden();}
    private static String bearer(HttpExchange e){String h=e.getRequestHeaders().getFirst("Authorization");return h!=null&&h.startsWith("Bearer ")?h.substring(7).trim():"";}
    private static String v(String b,String k){String needle="\""+k+"\"";int i=b.indexOf(needle);if(i<0)return "";i=b.indexOf(':',i+needle.length());if(i<0)return "";i++;while(i<b.length()&&Character.isWhitespace(b.charAt(i)))i++;if(i>=b.length()||b.charAt(i)!='\"')return "";StringBuilder s=new StringBuilder();for(i++;i<b.length();i++){char c=b.charAt(i);if(c=='\"')break;if(c=='\\'&&i+1<b.length())c=b.charAt(++i);s.append(c);}return s.toString();}
    private static String q(String s){if(s==null)return "\"\"";return "\""+s.replace("\\","\\\\").replace("\"","\\\"").replace("\r","\\r").replace("\n","\\n")+"\"";}
    private static String obj(Map<String,String> m){StringBuilder b=new StringBuilder("{");boolean first=true;for(var x:m.entrySet()){if(!first)b.append(',');first=false;b.append(q(x.getKey())).append(':').append(q(x.getValue()));}return b.append('}').toString();}
    private static String array(List<Map<String,String>> a){StringBuilder b=new StringBuilder("[");for(int i=0;i<a.size();i++){if(i>0)b.append(',');b.append(obj(a.get(i)));}return b.append(']').toString();}
    private static void json(HttpExchange e,int status,String body)throws IOException{byte[] b=body.getBytes(StandardCharsets.UTF_8);e.getResponseHeaders().set("Content-Type","application/json; charset=UTF-8");e.sendResponseHeaders(status,b.length);try(OutputStream o=e.getResponseBody()){o.write(b);}}
}
