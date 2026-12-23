package com.linkmind.finance.research;

import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.InformationTime;
import com.linkmind.finance.research.Research.*;
import com.linkmind.finance.research.ResearchArchive.Page;
import com.linkmind.finance.research.ResearchMapper.*;
import com.linkmind.finance.research.ResearchReview.Decision;
import com.linkmind.finance.research.ResearchReview.Relation;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ResearchReviewTest {
    private final UUID archive = UUID.randomUUID(), metric = UUID.randomUUID(), price = UUID.randomUUID();
    private final UUID hypothesis = UUID.randomUUID(), issuer = UUID.randomUUID(), security = UUID.randomUUID();
    private final UUID listing = UUID.randomUUID(), grant = UUID.randomUUID();
    private final LocalDate end = LocalDate.parse("2024-12-31");

    private Fact fact(boolean quote, String value, String basis, int year) {
        var time = Instant.parse((year+1)+"-03-01T00:00:00Z");
        var date = LocalDate.of(year,12,31);
        String measure = quote ? "close" : "operatingCash";
        return new Fact(new FactRef(UUID.randomUUID(),1,measure,"map1"),
                new Subject(issuer,quote ? security : null,quote ? listing : null,null,date),"TEST",measure,
                "synthetic","1","group","group",basis,Map.of(),new Fact.Period(null,date,"instant",year,
                null,null,null,"UTC",null,null),value,value,null,quote ? "price" : "money","CNY","1","signed",0,
                List.of(),new InformationTime(time,null,"UTC",time,time,time,false,null),
                new Fact.Provenance("fixture","document","v1","line",null,null,"1",null),Quality.available(),
                grant,1,time.plusSeconds(100000000L),null,List.of(),List.of());
    }

    private Claim observed(UUID id, Fact source) {
        return new Claim(id,Kind.fact,null,Author.system,null,State.supported,
                List.of(new Claim.Evidence(Role.support,source.ref(),null,null)),List.of(),null,null,null,null);
    }

    private Page page(int version, String cash, String closing, String basis, Decision choice) {
        return page(version,cash,closing,basis,choice,null,null);
    }

    private Page page(int version, String cash, String closing, String basis, Decision choice, String probability,
                      Instant captured) {
        int year = 2022+version;
        var asOf = Instant.parse((year+1)+"-04-01T00:00:00Z");
        var h = new Head(archive,UUID.randomUUID(),"合成",2,2,null);
        var record = new Edition(archive,version,UUID.randomUUID(),"x","assistant",asOf,"public","review",1,
                "fixture","anonymous","更新","[]","[]",captured==null ? asOf : captured);
        var cashFact = fact(false,cash,basis,year);
        var quote = fact(true,closing,"listing",year);
        var watch = new ResearchReview.Test(metric,Relation.below,version == 1 ? "80" : "1",end,price,choice,probability);
        var claim = new Claim(hypothesis,Kind.hypothesis,"收现能力稳定",Author.assistant,"一年",State.untested,
                List.of(new Claim.Evidence(Role.support,null,metric,null),new Claim.Evidence(Role.challenge,null,price,null)),
                List.of("提前收款"),end.plusMonths(4),"经营现金低于原定下限",null,null,watch);
        var claims = Claim.validate(List.of(observed(metric,cashFact),observed(price,quote),claim));
        return new Page(h,record,claims,ResearchEvidence.verify(claims,
                Map.of(cashFact.ref(),cashFact,quote.ref(),quote),Set.of(grant),Set.of()));
    }

    @Test void aPriceIncreaseDoesNotRescueAFailedOperatingTestOrRewriteItsThreshold() {
        var original = page(1,"100","10","same",Decision.hold);
        var later = page(2,"60","12","same",Decision.wait);
        var row = ResearchReview.compare(original,later).rows().getFirst().cells();
        assertTrue(row.get("outcome").contains("触发失效条件"));
        assertFalse(row.get("outcome").contains("未触发"));
        assertTrue(row.get("market").contains("上涨"));
        assertTrue(row.get("test").contains("80"));
        assertEquals("持有",row.get("scenario"));
    }

    @Test void allChoicesRemainInScopeWhenDoingNothingBeatsTheQuotedPrice() {
        for (var choice : Decision.values()) {
            var view = ResearchReview.compare(page(1,"100","10","same",choice),page(2,"100","8","same",choice));
            assertEquals(1,view.rows().size());
            var row = view.rows().getFirst().cells();
            assertTrue(row.get("outcome").contains("未触发失效条件"));
            assertTrue(row.get("market").contains("保留现金"));
        }
    }

    @Test void calibrateAgainstTheFrozenBinaryForecastAndNoChangeWithNoSurvivorFilter() {
        var original = page(1,"100","10","same",Decision.wait,"0.25",null);
        var later = page(2,"60","12","same",Decision.hold,"1",null);
        var row = ResearchReview.calibration(original,later).orElseThrow().rows().getFirst().cells();
        assertEquals("0.25",row.get("probability"));
        assertEquals("1 / 1",row.get("coverage"));
        assertEquals("1.000000",row.get("frequency"));
        assertEquals("0.562500",row.get("brier"));
        assertEquals("1.000000",row.get("baseline"));
        var unchanged = page(2,"100","8","same",Decision.noAction);
        var stable = ResearchReview.calibration(original,unchanged).orElseThrow().rows().getFirst().cells();
        assertEquals("0.062500",stable.get("brier"));
        assertEquals("0.000000",stable.get("baseline"));
        assertTrue(ResearchReview.calibration(page(1,"100","10","same",Decision.wait),later).isEmpty());
    }

    @Test void reconstructionAndUnresolvedOutcomesHaveSeparateDenominatorsAndNoInventedScores() {
        var later = page(2,"60","12","same",Decision.hold);
        var original = page(1,"100","10","same",Decision.hold,"0.25",Instant.parse("2025-07-01T00:00:00Z"));
        var row = ResearchReview.calibration(original,later).orElseThrow().rows().getFirst();
        assertEquals("1",row.cells().get("retrospective"));
        assertEquals("0 / 1",row.cells().get("coverage"));
        assertFalse(row.cells().containsKey("brier"));
        assertTrue(row.missing().containsKey("brier"));
        var changed = page(2,"60","12","acquisition",Decision.wait);
        var skipped = ResearchReview.calibration(original,changed).orElseThrow().rows().getFirst();
        assertEquals("1",skipped.cells().get("unresolved"));
        assertFalse(skipped.cells().containsKey("frequency"));
        for (var invalid : List.of("-0.01","1.1","25%","NaN"))
            assertThrows(IllegalArgumentException.class,()->page(1,"10","10","same",Decision.wait,invalid,null));
    }

    @Test void rejectHindsightChangedScopeAndLostComputationRights() {
        var original = page(1,"100","10","same",Decision.noAction);
        var changed = page(2,"60","12","acquired",Decision.wait);
        assertTrue(ResearchReview.compare(original,changed).rows().getFirst().cells().get("outcome").contains("不可比"));
        assertThrows(IllegalArgumentException.class,()->ResearchReview.compare(changed,original));
        var good = page(2,"60","12","same",Decision.wait);
        var denied = new Page(good.head(),good.edition(),good.claims(),
                ResearchEvidence.verify(good.claims(),good.checked().facts(),Set.of(),Set.of()));
        var row = ResearchReview.compare(original,denied).rows().getFirst().cells();
        assertTrue(row.get("outcome").contains("缺失"));
        assertTrue(row.get("market").contains("缺少"));
    }
}
