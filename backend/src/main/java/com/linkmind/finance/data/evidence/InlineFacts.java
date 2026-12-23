package com.linkmind.finance.data.evidence;

import org.w3c.dom.*;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.time.*;
import java.util.*;
import static com.linkmind.finance.data.evidence.FilingImport.Candidate;

/** Read the document itself only. No taxonomy downloads, entity resolution, HTML execution or XSLT. */
final class InlineFacts {
    private static final String IX="http://www.xbrl.org/2013/inlineXBRL";
    private static final String XBRL="http://www.xbrl.org/2003/instance";
    private static final String DIM="http://xbrl.org/2006/xbrldi";
    private static final String ISO="http://www.xbrl.org/2003/iso4217";
    private final Map<String,Element> ids=new HashMap<>();
    private final List<Element> facts=new ArrayList<>();
    private int remaining=200_000;
    private final long deadline=System.nanoTime()+5_000_000_000L;

    static List<Candidate> read(byte[] bytes) throws Exception {
        var factory=DocumentBuilderFactory.newDefaultNSInstance();
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING,true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities",false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities",false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd",false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        factory.setAttribute("http://www.oracle.com/xml/jaxp/properties/maxElementDepth","64");
        factory.setAttribute("http://www.oracle.com/xml/jaxp/properties/elementAttributeLimit","64");
        var builder=factory.newDocumentBuilder();
        builder.setEntityResolver((publicId,systemId)->{ throw new SAXException(); });
        builder.setErrorHandler(new DefaultHandler());
        var root=builder.parse(new ByteArrayInputStream(bytes)).getDocumentElement();
        var parser=new InlineFacts();
        parser.visit(root);
        var out=new ArrayList<Candidate>();
        var seen=new HashMap<List<?>,List<Integer>>();
        for (var element:parser.facts) {
            parser.budget();
            var candidate=parser.candidate(element,out.size());
            if (candidate.quality().presence()==Quality.Presence.AVAILABLE) {
                var key=List.of(candidate.metric(),candidate.taxonomy(),candidate.dimensions(),candidate.period(),candidate.unit(),candidate.currency());
                seen.computeIfAbsent(key,k->new ArrayList<>()).add(out.size());
            }
            out.add(candidate);
        }
        for (var indexes : seen.values()) {
            if (indexes.size()<2) continue;
            var first=out.get(indexes.getFirst());
            boolean different=indexes.stream().map(out::get).anyMatch(c ->
                    Fact.decimal(c.value()).compareTo(Fact.decimal(first.value()))!=0 || !Objects.equals(c.decimals(),first.decimals()));
            for (int i:indexes) {
                var c=out.get(i);
                out.set(i,new Candidate(c.metric(),c.raw(),c.value(),c.unit(),c.currency(),c.scale(),c.sign(),c.decimals(),
                        c.period(),c.taxonomy(),c.taxonomyVersion(),c.scope(),c.attribution(),c.comparabilityId(),c.dimensions(),
                        c.locator(),c.excerpt(),c.quality().with(different?Quality.Flag.CONFLICT:Quality.Flag.PARTIAL,
                        different?"duplicate_conflict":"duplicate_fact")));
            }
        }
        if (out.isEmpty()) throw new IllegalArgumentException();
        return out;
    }

    private void budget() {
        if (--remaining<0 || System.nanoTime()>deadline) throw new IllegalArgumentException();
    }
    private void visit(Element e) {
        budget();
        String id=e.getAttribute("id");
        if (!id.isBlank() && (id.length()>180 || ids.putIfAbsent(id,e)!=null)) throw new IllegalArgumentException();
        if ("script".equalsIgnoreCase(e.getLocalName()) || XMLConstants.W3C_XML_SCHEMA_NS_URI.equals(e.getNamespaceURI())
                || "http://www.w3.org/2001/XInclude".equals(e.getNamespaceURI())) throw new IllegalArgumentException();
        if (is(e,IX,"nonFraction") || !IX.equals(e.getNamespaceURI()) && e.hasAttribute("contextRef") && e.hasAttribute("unitRef")) {
            if (facts.size()>=FilingImport.ROWS) throw new IllegalArgumentException();
            facts.add(e);
        }
        for (Node n=e.getFirstChild();n!=null;n=n.getNextSibling()) if (n instanceof Element child) visit(child);
    }
    private static boolean is(Element e,String ns,String name) {
        return e!=null && ns.equals(e.getNamespaceURI()) && name.equals(e.getLocalName());
    }
    private static String one(Element e,String name) {
        var list=e.getElementsByTagNameNS(XBRL,name);
        if (list.getLength()!=1) throw new IllegalArgumentException();
        return list.item(0).getTextContent().strip();
    }
    private static String namespace(Element e,String name) {
        if (name.isBlank() || name.length()>256) throw new IllegalArgumentException();
        int i=name.indexOf(':');
        String uri=e.lookupNamespaceURI(i<0?null:name.substring(0,i));
        if (uri==null || uri.length()>256) throw new IllegalArgumentException();
        return uri;
    }
    private static String local(String qualified) { return qualified.substring(qualified.indexOf(':')+1); }

    private void collect(Element e,StringBuilder text) {
        for (Node n=e.getFirstChild();n!=null;n=n.getNextSibling()) {
            budget();
            if (n instanceof Element child) {
                if (!is(child,IX,"exclude")) collect(child,text);
            } else if (n.getNodeType()==Node.TEXT_NODE || n.getNodeType()==Node.CDATA_SECTION_NODE) text.append(n.getNodeValue());
            if (text.length()>512) throw new IllegalArgumentException();
        }
    }

    private String value(Element e) {
        var text=new StringBuilder();
        var visited=new HashSet<String>();
        for (;;) {
            collect(e,text);
            var next=e.getAttribute("continuedAt");
            if (next.isEmpty()) return text.toString().strip();
            if (!visited.add(next) || visited.size()>32 || !is(e=ids.get(next),IX,"continuation")) throw new IllegalArgumentException();
        }
    }

    private Candidate candidate(Element e,int index) {
        String name=is(e,IX,"nonFraction")?e.getAttribute("name"):e.getNodeName();
        String contextRef=e.getAttribute("contextRef"),unitRef=e.getAttribute("unitRef");
        var context=ids.get(contextRef);
        var unit=ids.get(unitRef);
        String locator="fact/"+index+"/context/"+contextRef+"/unit/"+unitRef;
        String raw=value(e);
        try {
            if (!is(context,XBRL,"context") || !is(unit,XBRL,"unit")) throw new IllegalArgumentException();
            String taxonomy=namespace(e,name);
            var dimensions=new TreeMap<String,String>();
            dimensions.put("entity",one(context,"identifier"));
            var members=context.getElementsByTagNameNS(DIM,"explicitMember");
            if (members.getLength()>32 || context.getElementsByTagNameNS(DIM,"typedMember").getLength()>0)
                throw new IllegalArgumentException();
            for (int i=0;i<members.getLength();i++) {
                Element member=(Element)members.item(i);
                String key=member.getAttribute("dimension"),v=member.getTextContent().strip();
                if (dimensions.put(namespace(member,key)+"#"+local(key),namespace(member,v)+"#"+local(v))!=null)
                    throw new IllegalArgumentException();
            }
            boolean instant=context.getElementsByTagNameNS(XBRL,"instant").getLength()==1;
            LocalDate start=instant?null:LocalDate.parse(one(context,"startDate"));
            LocalDate end=LocalDate.parse(one(context,instant?"instant":"endDate"));
            long days=start==null?0:java.time.temporal.ChronoUnit.DAYS.between(start,end)+1;
            Integer weeks=days>0 && days%7==0 && days<=371?(int)(days/7):null;
            var period=new Fact.Period(start,end,instant?"instant":"duration",null,weeks,null,null,"UTC",null,null);
            String measure=one(unit,"measure");
            String measureNS=namespace((Element)unit.getElementsByTagNameNS(XBRL,"measure").item(0),measure);
            String unitName=local(measure);
            boolean money=ISO.equals(measureNS);
            if (money) Currency.getInstance(unitName);
            else if (!XBRL.equals(measureNS) || !Set.of("pure","shares").contains(unitName)) throw new IllegalArgumentException();
            int power=e.hasAttribute("scale")?Integer.parseInt(e.getAttribute("scale")):0;
            if (Math.abs((long)power)>18) throw new IllegalArgumentException();
            var multiplier=java.math.BigDecimal.ONE.scaleByPowerOfTen(power);
            String precision=e.getAttribute("decimals");
            Integer decimals=precision.equals("INF") || precision.isEmpty()?null:Integer.valueOf(precision);
            if (decimals!=null && Math.abs((long)decimals)>38) throw new IllegalArgumentException();
            String nil=e.getAttributeNS(XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI,"nil");
            boolean missing=Set.of("true","1").contains(nil);
            String sign=e.getAttribute("sign");
            if (!Set.of("","-").contains(sign) || !Set.of("","true","1","false","0").contains(nil)
                    || missing && !raw.isEmpty()) throw new IllegalArgumentException();
            String normalized=null;
            if (!missing) {
                var number=FilingImport.number(transform(e,raw));
                if (!sign.isEmpty() && number.signum()<0) throw new IllegalArgumentException();
                normalized=(sign.isEmpty()?number:number.negate()).multiply(multiplier).toPlainString();
            }
            var quality=missing?Quality.gap(Quality.Presence.MISSING,"xbrl_nil"):
                    Quality.available().with(Quality.Flag.UNVERIFIED,"verify_taxonomy_scope_and_entity");
            return new Candidate(local(name),raw,normalized,money?"money":unitName,money?unitName:"N/A",
                    multiplier.toPlainString(),sign.isEmpty()?"reported":"negative",decimals,period,taxonomy,null,
                    null,null,null,dimensions,locator,raw,quality);
        } catch (IllegalArgumentException | DateTimeException unsupported) {
            return new Candidate(name,raw,null,null,null,null,"reported",null,null,null,null,null,null,
                    null,Map.of(),locator,raw,Quality.gap(Quality.Presence.UNSUPPORTED,"xbrl_context_or_transform"));
        }
    }

    private String transform(Element e,String raw) {
        String format=e.getAttribute("format");
        if (format.isEmpty()) return raw;
        String ns=namespace(e,format);
        if (!ns.startsWith("http://www.xbrl.org/inlineXBRL/transformation/")) throw new IllegalArgumentException();
        return switch(local(format)) {
            case "num-dot-decimal","numdotdecimal" -> raw;
            case "num-comma-decimal","numcommadecimal" -> raw.replace('.',':').replace(',','.').replace(':',',');
            case "zerodash","fixed-zero" -> {
                if (!Set.of("-","–","—").contains(raw)) throw new IllegalArgumentException();
                yield "0";
            }
            default -> throw new IllegalArgumentException();
        };
    }
}
