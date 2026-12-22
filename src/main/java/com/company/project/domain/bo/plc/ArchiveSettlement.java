package com.company.project.domain.bo.plc;

/** Independent completion checks. Missing implementations mean that raw evidence must be retained. */
public interface ArchiveSettlement {
    enum Stage { RUNS, WRITES, FIELD_EVENTS, CSV, DATABASE }
    record Commit(String source,String processor,String session,long sequence) {}
    default java.util.List<Commit> checkpoints(){return java.util.List.of();}
    default boolean stillCommitted(Commit commit){return false;}
    Stage archiveStage();
    boolean settledForArchive();
    default String archiveEvidence(){return archiveStage().name();}
}
