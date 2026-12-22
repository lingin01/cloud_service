package com.company.project.info.buffer.plc;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * Process-local handoff evidence. Two sequence numbers and one SHA-256 per slot.
 * A collision, restart or missing entry only loses automatic clearance, never the archive.
 */
final class PlcHandledSegments {
    private static final int SLOTS=200_003;
    private static final int SHA_BYTES=32;
    private record Table(long[] first,long[] last,byte[] hashes) {}
    private Table table;

    synchronized void enable(){
        if(table==null)table=new Table(new long[SLOTS],new long[SLOTS],new byte[SLOTS*SHA_BYTES]);
    }
    private static int slot(long first){return (int)(first%SLOTS);}
    synchronized void record(long first,long last,String digest){
        if(table==null)return;
        int i=slot(first);
        byte[] sha=HexFormat.of().parseHex(digest);
        System.arraycopy(sha,0,table.hashes,i*SHA_BYTES,SHA_BYTES);
        table.first[i]=first;
        table.last[i]=last;
    }
    synchronized boolean observed(PlcSegmentArchive.Part part){
        int i=slot(part.first());
        return table!=null && table.first[i]==part.first() && table.last[i]==part.last();
    }
    synchronized boolean matches(PlcSegmentArchive.Entry entry){
        var part=PlcSegmentArchive.part(java.nio.file.Path.of(entry.name()),entry.size());
        if(part==null || !observed(part))return false;
        int start=slot(part.first())*SHA_BYTES;
        return Arrays.equals(table.hashes,start,start+SHA_BYTES,HexFormat.of().parseHex(entry.sha256()),0,SHA_BYTES);
    }
}
