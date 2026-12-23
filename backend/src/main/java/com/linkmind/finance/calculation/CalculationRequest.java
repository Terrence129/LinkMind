package com.linkmind.finance.calculation;

import com.linkmind.finance.data.evidence.Fact;
import com.linkmind.finance.data.evidence.FactRef;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.util.*;

/** A field selector is a shorthand for an unambiguous, already bound fact. Never deserialize a trusted graph. */
public final class CalculationRequest {
    private CalculationRequest() {}

    public static void extend(ObjectMapper json,ObjectNode schema) {
        var properties=(ObjectNode)schema.get("properties");
        schema.remove("required");
        properties.putObject("method").put("type","string");
        properties.putObject("version").put("type","string").putArray("enum").add("2");
        var item=json.createObjectNode().put("type","object").put("additionalProperties",false);
        item.putArray("required").add("role");
        var fields=item.putObject("properties");
        fields.putObject("role").put("type","string");
        fields.putObject("nodeId").put("type","string");
        fields.set("factRef",object(json,"documentId","rev","factKey","mappingVersion"));
        fields.set("field",object(json,"metric","end"));
        var literal=object(json,"author","basis","quantity");
        var quantity=object(json,"value","unit","currency","scale","period","metric","subject","scope","comparabilityId");
        var values=(ObjectNode)quantity.get("properties");
        values.putObject("currency").putArray("type").add("string").add("null");
        values.set("period",object(json,"start","end","fiscalYear","quarter","basis"));
        var inputs=(ObjectNode)literal.get("properties");
        inputs.putObject("author").put("type","string").putArray("enum").add("assistant");
        inputs.set("quantity",quantity);
        fields.set("literal",literal);
        for (String name:List.of("operands","scenario"))
            properties.putObject(name).put("type","array").put("maxItems",128).set("items",item);
    }

    private static ObjectNode object(ObjectMapper json,String... keys) {
        var schema=json.createObjectNode().put("type","object").put("additionalProperties",false);
        var required=schema.putArray("required");
        var fields=schema.putObject("properties");
        for (String key:keys) {
            required.add(key);
            fields.putObject(key).put("type",Set.of("scale","fiscalYear","quarter","rev").contains(key)?"integer":"string");
        }
        return schema;
    }

    public static CalcInput parse(JsonNode request,List<Fact> bound) {
        if (!request.isObject() || !Set.of("method","version","operands","scenario").containsAll(request.propertyNames()))
            throw new IllegalArgumentException("calculation_fields");
        return new CalcInput(text(request,"method"),text(request,"version"),parseRows(request.path("operands"),bound),
                request.has("scenario")?parseRows(request.get("scenario"),bound):List.of());
    }

    private static List<Operand> parseRows(JsonNode rows,List<Fact> bound) {
        if (!rows.isArray() || rows.size()>128) throw new IllegalArgumentException("calculation_size");
        var result=new ArrayList<Operand>();
        for (var row:rows) {
            if (!row.isObject() || row.size()!=2) throw new IllegalArgumentException("ambiguous_operand");
            var role=text(row,"role");
            if (row.has("literal")) result.add(new Operand(role,null,null,literal(row.get("literal"))));
            else if (row.has("nodeId")) result.add(new Operand(role,null,text(row,"nodeId"),null));
            else {
                FactRef ref;
                if (row.has("field")) {
                    var field=row.get("field");
                    size(field,2);
                    String name=text(field,"metric");
                    var end=LocalDate.parse(text(field,"end"));
                    var candidates=bound.stream().filter(f->name.equals(f.metric()) && end.equals(f.period().end())).toList();
                    if (candidates.size()!=1) throw new IllegalArgumentException("ambiguous_or_missing_field");
                    ref=candidates.getFirst().ref();
                } else {
                    var fact=row.path("factRef");
                    size(fact,4);
                    var id=text(fact,"documentId");
                    if (id.length()!=36) throw new IllegalArgumentException("document_id");
                    ref=new FactRef(UUID.fromString(id),integer(fact,"rev"),text(fact,"factKey"),text(fact,"mappingVersion"));
                }
                result.add(new Operand(role,ref,null,null));
            }
        }
        return result;
    }

    private static Operand.Literal literal(JsonNode literal) {
        size(literal,3);
        if (!text(literal,"author").equals("assistant")) throw new IllegalArgumentException("unauthorized_author");
        var q=literal.path("quantity");
        size(q,9);
        var p=q.path("period");
        size(p,5);
        var period=new Operand.Period(LocalDate.parse(text(p,"start")),LocalDate.parse(text(p,"end")),
                integer(p,"fiscalYear"),integer(p,"quarter"),text(p,"basis"));
        var amount=new Operand.Quantity(text(q,"value"),text(q,"unit"),q.path("currency").isNull()?null:text(q,"currency"),
                integer(q,"scale"),period,text(q,"metric"),text(q,"subject"),text(q,"scope"),text(q,"comparabilityId"));
        return new Operand.Literal(amount,Operand.Author.assistant,text(literal,"basis"));
    }

    private static String text(JsonNode node,String key) {
        var value=node.path(key);
        if (!value.isString()) throw new IllegalArgumentException("string_required");
        return value.asString();
    }

    private static int integer(JsonNode node,String key) {
        var value=node.path(key);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) throw new IllegalArgumentException("integer_required");
        return value.asInt();
    }

    private static void size(JsonNode node,int n) {
        if (!node.isObject() || node.size()!=n) throw new IllegalArgumentException("unexpected_fields");
    }
}
