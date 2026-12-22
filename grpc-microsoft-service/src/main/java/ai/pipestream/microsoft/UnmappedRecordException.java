package ai.pipestream.microsoft;

/** Graph answered with a record that cannot be mapped to an entity. */
final class UnmappedRecordException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Wraps what the mapping threw.
     *
     * @param cause the failure
     */
    UnmappedRecordException(RuntimeException cause) {
        super("the record Graph returned cannot be mapped: " + cause.getMessage(), cause);
    }
}
