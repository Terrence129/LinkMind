package com.linkmind.connector.finance;

import com.linkmind.connector.protocol.ConnectorHttp;
import com.linkmind.finance.data.source.InformationTime;
import tools.jackson.databind.JsonNode;

import java.time.*;
import java.util.*;
import java.util.function.Function;

/** EDGAR catalog, history shards and filing exhibits. SEC acceptance is never publication. */
final class SecFilings {
    private static final String SUBMISSIONS="https://data.sec.gov/submissions/";
    private static final String ARCHIVES="https://www.sec.gov/Archives/edgar/data/";
    private static final Set<String> FORMS=Set.of("10-K","10-Q","8-K","20-F","6-K","40-F","NPORT-P","13F-HR");
    private final Function<String,String> get;

    SecFilings(ConnectorHttp http, String client, SourceDispatch gate) {
        if (client==null || client.length()>180 || !client.matches("[ -~]+ [^ <>@]+@[^ <>@]+[.][A-Za-z]{2,}"))
            throw new SourceDispatch.Rejected("sec_client_identity_required");
        get=url -> gate.exchange(()->http.sendLimited("GET",url,Map.of("User-Agent",client,
                "Accept","application/json, application/xhtml+xml, text/html"),null,gate.bytes(),gate.millis())).body();
    }

    record Filing(String cik,String accession,String form,LocalDate filed,LocalDate reportDate,String primary,
                  String accepted) {
        Filing {
            if (!cik.matches("[0-9]{10}") || !accession.matches("[0-9]{10}-[0-9]{2}-[0-9]{6}")
                    || !safe(primary) || filed==null) throw new IllegalArgumentException("invalid_filing");
        }
        String base() { return ARCHIVES+Long.parseLong(cik)+"/"+accession.replace("-","")+"/"; }
        String url() { return base()+primary; }
        InformationTime information(Instant received) {
            return new InformationTime(null,filed,"America/New_York",null,received,received,false,null);
        }
    }

    static String padded(String cik) {
        if (cik==null || !cik.matches("[0-9]{1,10}") || Long.parseLong(cik)==0) throw new IllegalArgumentException("invalid_cik");
        return String.format(Locale.ROOT,"%010d",Long.parseLong(cik));
    }

    static boolean safe(String file) {
        return file!=null && file.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,140}[.](?i:htm|html|xml|xhtml|txt)")
                && !file.contains("..");
    }

    List<Filing> catalog(String cik,LocalDate from,LocalDate to) {
        return catalog(cik,from,to,get);
    }

    static List<Filing> catalog(String cik,LocalDate from,LocalDate to,Function<String,String> get) {
        String id=padded(cik);
        var response=SourceReader.JSON.readTree(get.apply(SUBMISSIONS+"CIK"+id+".json"));
        if (!padded(response.path("cik").asString("")).equals(id)) throw new IllegalArgumentException("wrong_issuer");
        Map<String,Filing> rows=new LinkedHashMap<>();
        append(id,response.at("/filings/recent"),from,to,rows);
        var shards=response.at("/filings/files");
        if (!shards.isArray()) throw new IllegalArgumentException("missing_history");
        var paths=new HashSet<String>();
        for (var shard:shards) {
            var lower=LocalDate.parse(shard.path("filingFrom").asString(""));
            var upper=LocalDate.parse(shard.path("filingTo").asString(""));
            if (lower.isAfter(upper)) throw new IllegalArgumentException("invalid_shard");
            if (lower.isAfter(to) || upper.isBefore(from)) continue;
            String file=shard.path("name").asString("");
            if (!file.matches("CIK"+id+"-submissions-[0-9]{3,6}[.]json") || !paths.add(file))
                throw new IllegalArgumentException("invalid_shard");
            append(id,SourceReader.JSON.readTree(get.apply(SUBMISSIONS+file)),from,to,rows);
        }
        return rows.values().stream().sorted(Comparator.comparing(Filing::filed).reversed()).toList();
    }

    private static void append(String id,JsonNode block,LocalDate from,LocalDate to,Map<String,Filing> rows) {
        int n=block.path("accessionNumber").size();
        for (String key:List.of("accessionNumber","form","filingDate","primaryDocument","reportDate","acceptanceDateTime"))
            if (!block.path(key).isArray() || block.get(key).size()!=n) throw new IllegalArgumentException("incomplete_shard");
        for (int i=0;i<n;i++) {
            String form=block.get("form").get(i).asString("");
            if (!FORMS.contains(form.endsWith("/A")?form.substring(0,form.length()-2):form)) continue;
            var date=LocalDate.parse(block.get("filingDate").get(i).asString(""));
            if (date.isBefore(from) || date.isAfter(to)) continue;
            String report=block.get("reportDate").get(i).asString("");
            var filing=new Filing(id,block.get("accessionNumber").get(i).asString(""),form,date,
                    report.isBlank()?null:LocalDate.parse(report),block.get("primaryDocument").get(i).asString(""),
                    block.get("acceptanceDateTime").get(i).asString(""));
            var previous=rows.putIfAbsent(filing.accession,filing);
            if (previous!=null && !previous.equals(filing)) throw new IllegalArgumentException("accession_conflict");
            if (rows.size()>2048) throw new IllegalArgumentException("narrow_period");
        }
    }

    List<String> attachments(Filing filing) {
        var files=SourceReader.JSON.readTree(get.apply(filing.base()+"index.json")).at("/directory/item");
        if (!files.isArray() || files.size()>2048) throw new IllegalArgumentException("invalid_archive_index");
        var names=new LinkedHashSet<String>();
        for (var entry:files) {
            String name=entry.path("name").asString("");
            if (safe(name) && !name.equals(filing.primary)) names.add(name);
        }
        return List.copyOf(names);
    }

    byte[] document(Filing filing,String file) {
        if (!safe(file) || !filing.primary.equals(file) && !attachments(filing).contains(file))
            throw new IllegalArgumentException("unlisted_document");
        return get.apply(filing.base()+file).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
