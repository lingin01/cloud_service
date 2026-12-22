package com.company.project.repository.cleaning;

import com.company.project.domain.bo.CleaningSystemTopologyBo;
import java.util.Optional;

/** 设备档案保存圆环自重与设备映射，不把 3 吨当成实时拉力阈值。 */
public interface CleaningDeviceDao {
    /**
     * 按通信设备内部编号读取系统拓扑和设备归属。
     *
     * @param deviceId 通信设备内部编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<CleaningSystemTopologyBo> findByDeviceId(String deviceId);
    /**
     * 按系统内部编号读取系统拓扑和设备档案。
     *
     * @param cleaningSystemId 系统内部编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<CleaningSystemTopologyBo> findBySystemId(String cleaningSystemId);
    /**
     * 新增系统拓扑及动力设备、传感器映射档案。
     *
     * @param topology 待新增的系统、动力设备及传感器拓扑
     */
    void insertNew(CleaningSystemTopologyBo topology);
}
