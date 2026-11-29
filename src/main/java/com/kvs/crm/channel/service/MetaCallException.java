package com.kvs.crm.channel.service;

/** A call to Meta that was refused or failed. The settings controller answers 422 with the details. */
public class MetaCallException extends RuntimeException {

    private final MetaError error;

    public MetaCallException(MetaError error) {
        super(error.message());
        this.error = error;
    }

    public MetaError error() {
        return error;
    }
}
