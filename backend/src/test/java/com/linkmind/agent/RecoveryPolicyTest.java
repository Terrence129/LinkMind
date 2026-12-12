package com.linkmind.agent;

import com.linkmind.model.ModelClient.Result;
import com.linkmind.model.ModelFault;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryPolicyTest {
    @Test void bothTheDecisionAndTheTurnHaveLimits() {
        var recovery = new RecoveryPolicy();
        var transientError = Result.failure("MODEL_CONNECTION_LOST",null);
        assertTrue(recovery.reserve(transientError,0,20000)>0);
        assertTrue(recovery.reserve(transientError,1,20000)>0);
        assertEquals(0,recovery.reserve(transientError,2,20000));
        assertEquals(0,recovery.reserve(Result.failure("MODEL_RESPONSE_FAILED",null),1,20000));
        assertTrue(recovery.reserve(transientError,0,20000)>0);
        assertEquals(0,recovery.reserve(transientError,0,20000));
    }

    @Test void honorsRetryAfterWithoutExceedingEitherTimeLimit() {
        var recovery = new RecoveryPolicy();
        var fault = new ModelFault("MODEL_RATE_LIMIT",429,null,null,8000L);
        var failure = new Result(fault.reason(),null,List.of(),List.of(),fault);
        assertEquals(0,recovery.reserve(failure,0,8000));
        assertEquals(8000,recovery.reserve(failure,0,30000));
        assertEquals(0,recovery.reserve(failure,1,30000));
        assertEquals(0,recovery.reserve(Result.failure("MODEL_AUTH",null),0,30000));
    }
}
