package com.linkmind.model;

public class ModelFailure extends RuntimeException {
    public ModelFailure(String reason) {
        super(reason);
    }
}
