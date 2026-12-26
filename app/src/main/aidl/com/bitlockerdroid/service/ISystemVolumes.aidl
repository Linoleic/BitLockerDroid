package com.bitlockerdroid.service;

interface ISystemVolumes {
    void destroy() = 16777114;
    String remount(String disk, long inode, in String[] ids, in String[] uuids) = 1;
    String release(String disk, long inode, in String[] ids, in String[] uuids) = 2;
    String restore(String disk, long inode, in String[] ids, in String[] uuids) = 3;
}
