package com.ttt.vivm.dao.operation.record;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;

@TableName("vm")
public class VmRecord {
    @TableId(type = IdType.AUTO)
    public Integer vmId;
    public String vmName;
    public int vmType;
    public int vmStatus;
    public LocalDateTime vmCreateTime;
    public long vmSize;
    public String vmMac;
    public String vmVnc;
    public String vmUuid;
}
