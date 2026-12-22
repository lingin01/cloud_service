package com.company.project.domain.bo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Page;
import java.nio.file.Path;
/** 绑定账号和系统的导出操作，不接受客户端文件路径。 */
public interface ExportAccess {
    /**
     * 登记后台导出任务，并处理请求幂等。
     *
     * @param requestId 原请求的幂等编号
     * @param type 周期类型或导出类型
     * @param unit 导出计量单位
     * @param selection 导出范围、对象及指标筛选条件
     * @return 对应的查询结果、保存结果或操作状态
     */
    ExportTaskBo create(String requestId,String type,String unit,ExportTaskBo.Selection selection);
    /**
     * 按导出类型和状态分页查询有权访问的导出任务。
     *
     * @param type 周期类型或导出类型
     * @param state 需要筛选的任务状态
     * @param offset 从0开始的分页偏移量
     * @param limit 本次最多读取的记录条数
     * @return 符合条件的数据分页及总条数
     */
    Page<ExportTaskBo> list(String type,String state,int offset,int limit);
    /**
     * 按任务编号读取导出进度、状态和文件信息。
     *
     * @param taskCode 导出任务编号
     * @return 对应的查询结果、保存结果或操作状态
     */
    ExportTaskBo task(String taskCode);
    /**
     * 校验任务及文件归属后取得已发布文件的下载信息。
     *
     * @param taskCode 导出任务编号
     * @param fileCode 任务内已发布文件的稳定编号
     * @return 文件路径、文件名、内容类型及文件长度
     */
    Download download(String taskCode,String fileCode);
    record Download(Path path,String fileName,String mediaType,long sizeBytes) { }
}
