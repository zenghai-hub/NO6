package com.cl.service;

import com.baomidou.mybatisplus.mapper.EntityWrapper;
import com.cl.entity.*;
import com.cl.service.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Array;
import java.text.SimpleDateFormat;
import java.util.*;

@Service
public class NotificationService {

    @Autowired
    private TongzhijiluService tongzhijiluService;

    @Autowired
    private JiuzhentongzhiService jiuzhentongzhiService;

    @Autowired
    private YonghuService yonghuService;

    @Autowired
    private YishengService yishengService;

    @Autowired
    private MessagesService messagesService;

    // 线程安全的日期格式化器（替换原有非线程安全的SimpleDateFormat）
    private static final String DATE_FORMAT = "yyyy-MM-dd HH:mm:ss";
    private static final ThreadLocal<SimpleDateFormat> sdf = ThreadLocal.withInitial(
            () -> new SimpleDateFormat(DATE_FORMAT)
    );

    /**
     * 发送预约成功通知（核心入口）
     * 修改点：调用sendAllReminders时，直接触发提醒发送，而非延迟
     */
    @Transactional
    public void sendAppointmentNotification(YishengyuyueEntity yuyue) {
        // 1. 查询用户通知渠道配置（短信/站内信开关）
        YonghuEntity yonghu = yonghuService.selectOne(
                new EntityWrapper<YonghuEntity>().eq("zhanghao", yuyue.getZhanghao())
        );

        // 2. 创建基础就诊通知记录
        String tongzhibianhao = String.valueOf(System.currentTimeMillis());
        String tongzhineirong = buildNotificationContent(yuyue);

        JiuzhentongzhiEntity tongzhi = new JiuzhentongzhiEntity();
        tongzhi.setTongzhibianhao(tongzhibianhao);
        tongzhi.setYishengzhanghao(yuyue.getYishengzhanghao());
        tongzhi.setDianhua(yuyue.getDianhua());
        tongzhi.setJiuzhenshijian(yuyue.getYuyueshijian());
        tongzhi.setTongzhishijian(new Date());
        tongzhi.setZhanghao(yuyue.getZhanghao());
        tongzhi.setShouji(yuyue.getShouji());
        tongzhi.setTongzhibeizhu("预约成功通知：" + tongzhineirong);
        jiuzhentongzhiService.insert(tongzhi);

        // 3. 解析用户通知渠道开关
        boolean smsEnabled = true;
        boolean messageEnabled = true;
        if (yonghu != null) {
            smsEnabled = yonghu.getSmsEnabled() != null && yonghu.getSmsEnabled() == 1;
            messageEnabled = yonghu.getMessageEnabled() != null && yonghu.getMessageEnabled() == 1;
        }

        // 4. 发送预约成功即时通知
        if (smsEnabled) {
            createNotificationRecord(yuyue, tongzhibianhao, tongzhineirong, "sms", "预约成功通知");
        }
        if (messageEnabled) {
            createNotificationRecord(yuyue, tongzhibianhao, tongzhineirong, "站内信", "预约成功通知");
        }

        // 5. 立即发送所有后续提醒（核心修改：不再延迟，即时发送）
        sendAllReminders(yuyue, yonghu);
    }

    /**
     * 创建通知记录（扩展字段：补充备注、管理员处理字段）
     * 修改点：
     * 1. 新增reminderType参数，标记通知类型（预约成功/24小时提醒/2小时提醒）
     * 2. 补充管理员处理相关字段（供后台查看/处理）
     */
    /**
     * 空白提交
     * @param yuyue
     * @param tongzhibianhao
     * @param tongzhineirong
     * @param qudao
     * @param reminderType
     */
    private void createNotificationRecord(YishengyuyueEntity yuyue, String tongzhibianhao,
                                          String tongzhineirong, String qudao, String reminderType) {
        TongzhijiluEntity record = new TongzhijiluEntity();
        record.setTongzhibianhao(tongzhibianhao);
        record.setYuyuebianhao(yuyue.getYuyuebianhao());
        record.setYishengzhanghao(yuyue.getYishengzhanghao());
        record.setDianhua(yuyue.getDianhua());
        record.setZhanghao(yuyue.getZhanghao());
        record.setShouji(yuyue.getShouji());
        record.setJiuzhenshijian(yuyue.getYuyueshijian());
        record.setTongzhineirong(tongzhineirong);
        record.setFasongqudao(qudao);
        record.setFasongzhuangtai("待发送");
        record.setChongshicishu(0);
        record.setZuidachongshi(3);
        record.setXiacichongshishijian(new Date()); // 即时发送：下次重试时间设为当前时间
        record.setBeizhu(reminderType); // 标记通知类型

        // 新增：管理员处理相关字段（供后台查看/操作）
        record.setHandleStatus("未处理"); // 未处理/已处理/忽略
        record.setHandleUser(null); // 处理人账号
        record.setHandleTime(null); // 处理时间
        record.setHandleRemark(null); // 处理备注

        // 插入记录并立即发送
        tongzhijiluService.insert(record);
        processNotification(record);
    }

    /**
     * 构建预约成功通知内容
     */
    private String buildNotificationContent(YishengyuyueEntity yuyue) {
        StringBuilder sb = new StringBuilder();
        sb.append("尊敬的用户，您已成功预约医生【").append(yuyue.getYishengzhanghao()).append("】");
        sb.append("，预约时间：").append(sdf.get().format(yuyue.getYuyueshijian()));
        sb.append("，请按时就诊。如有变动请及时联系医生，电话：").append(yuyue.getDianhua());
        return sb.toString();
    }

    /**
     * 处理通知发送（核心发送逻辑）
     * 修改点：
     * 1. 完善异常捕获，补充更详细的失败原因
     * 2. 优化重试时间计算逻辑（即时发送失败后，5分钟重试）
     */
    public void processNotification(TongzhijiluEntity record) {
        // 加锁防止并发修改（可选，根据实际业务场景）
        synchronized (record.getTongzhibianhao().intern()) {
            try {
                boolean success = false;
                String failReason = null;

                // 根据渠道发送通知
                if ("站内信".equals(record.getFasongqudao())) {
                    success = sendInternalMessage(record);
                    if (!success) {
                        failReason = "站内信发送失败：用户不存在或消息插入异常";
                    }
                } else if ("sms".equals(record.getFasongqudao())) {
                    success = sendSms(record);
                    if (!success) {
                        failReason = String.format("短信发送失败：手机号[%s]无效（非11位）或短信服务不可用", record.getShouji());
                    }
                } else {
                    failReason = "未知发送渠道：" + record.getFasongqudao();
                }

                // 更新发送状态
                if (success) {
                    record.setFasongzhuangtai("成功");
                    record.setFasongshijian(new Date());
                    record.setShibaoyuanyin(null);
                    record.setXiacichongshishijian(null); // 成功后清空重试时间
                } else {
                    record.setFasongzhuangtai("失败");
                    record.setShibaoyuanyin(failReason);
                    record.setChongshicishu(record.getChongshicishu() + 1);

                    // 重试逻辑：未达最大重试次数则5分钟后重试，否则停止
                    if (record.getChongshicishu() < record.getZuidachongshi()) {
                        Calendar cal = Calendar.getInstance();
                        cal.add(Calendar.MINUTE, 5);
                        record.setXiacichongshishijian(cal.getTime());
                    } else {
                        record.setXiacichongshishijian(null);
                        record.setHandleStatus("需处理"); // 达到最大重试次数，标记为需管理员处理
                    }
                }
                tongzhijiluService.updateById(record);

            } catch (Exception e) {
                // 捕获所有异常，详细记录失败原因
                record.setFasongzhuangtai("失败");
                record.setShibaoyuanyin(String.format("发送异常：%s，异常堆栈：%s", e.getMessage(), getStackTrace(e)));
                record.setChongshicishu(record.getChongshicishu() + 1);

                // 重试逻辑
                if (record.getChongshicishu() < record.getZuidachongshi()) {
                    Calendar cal = Calendar.getInstance();
                    cal.add(Calendar.MINUTE, 5);
                    record.setXiacichongshishijian(cal.getTime());
                } else {
                    record.setXiacichongshishijian(null);
                    record.setHandleStatus("需处理");
                }
                tongzhijiluService.updateById(record);
            }
        }
    }

    /**
     * 发送站内信
     */
    private boolean sendInternalMessage(TongzhijiluEntity record) {
        try {
            YonghuEntity yonghu = yonghuService.selectOne(
                    new EntityWrapper<YonghuEntity>().eq("zhanghao", record.getZhanghao())
            );
            if (yonghu == null) {
                return false;
            }

            MessagesEntity message = new MessagesEntity();
            message.setUserid(yonghu.getId());
            message.setUsername(yonghu.getXingming());
            message.setAvatarurl(yonghu.getTouxiang());
            message.setContent("【就诊通知】" + record.getTongzhineirong());
            message.setAddtime(new Date());
            messagesService.insert(message);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 发送短信（此处仅做基础校验，需替换为实际短信服务商API）
     */
    private boolean sendSms(TongzhijiluEntity record) {
        String phone = record.getShouji();
        // 基础手机号校验：非空+11位+数字
        if (phone == null || phone.length() != 11 || !phone.matches("^[0-9]+$")) {
            return false;
        }

        // 此处替换为实际短信发送API调用（示例：调用阿里云/腾讯云短信接口）
        // 示例：return smsService.send(phone, record.getTongzhineirong());
        return true; // 临时返回true，需根据实际接口修改
    }

    /**
     * 重试失败的通知（供定时任务调用）
     * 修改点：查询条件优化，仅重试未达最大次数、有重试时间且时间已到的记录
     */
    public void retryFailedNotifications() {
        List<String> strings = new ArrayList<>(Arrays.asList("未处理","需处理"));
        List<TongzhijiluEntity> failedList = tongzhijiluService.selectList(
                new EntityWrapper<TongzhijiluEntity>()
                        .eq("fasongzhuangtai", "失败")
                        .lt("chongshicishu", 3)
                        .isNotNull("xiacichongshishijian")
                        .le("xiacichongshishijian", new Date())
                        .in("handleStatus", strings) // 仅处理未被管理员处理的记录
        );

        for (TongzhijiluEntity record : failedList) {
            processNotification(record);
        }
    }

    /**
     * 发送所有提醒（核心修改：即时发送，不再延迟）
     * @param yuyue 预约信息
     * @param yonghu 用户信息（避免重复查询）
     */
    public void sendAllReminders(YishengyuyueEntity yuyue, YonghuEntity yonghu) {
        // 1. 解析用户通知渠道开关
        boolean smsEnabled = yonghu == null || (yonghu.getSmsEnabled() != null && yonghu.getSmsEnabled() == 1);
        boolean messageEnabled = yonghu == null || (yonghu.getMessageEnabled() != null && yonghu.getMessageEnabled() == 1);

        // 2. 构建24小时提醒内容并即时发送
        sendInstantReminder(yuyue, smsEnabled, messageEnabled, "就诊前24小时提醒", 24);

        // 3. 构建2小时提醒内容并即时发送
        sendInstantReminder(yuyue, smsEnabled, messageEnabled, "就诊前2小时提醒", 2);
    }

    /**
     * 即时发送提醒（核心新增方法）
     * @param yuyue 预约信息
     * @param smsEnabled 短信开关
     * @param messageEnabled 站内信开关
     * @param reminderType 提醒类型
     * @param hoursBefore 提前小时数（仅用于内容展示）
     */
    private void sendInstantReminder(YishengyuyueEntity yuyue, boolean smsEnabled,
                                     boolean messageEnabled, String reminderType, int hoursBefore) {
        String tongzhibianhao = System.currentTimeMillis() + "_" + hoursBefore + "_" + System.nanoTime();
        String tongzhineirong = String.format("【%s】您预约的医生【%s】就诊时间为%s，请提前做好准备。",
                reminderType, yuyue.getYishengzhanghao(), sdf.get().format(yuyue.getYuyueshijian()));

        // 即时发送短信提醒
        if (smsEnabled) {
            createNotificationRecord(yuyue, tongzhibianhao, tongzhineirong, "sms", reminderType);
        }

        // 即时发送站内信提醒
        if (messageEnabled) {
            createNotificationRecord(yuyue, tongzhibianhao + "_msg", tongzhineirong, "站内信", reminderType);
        }
    }

    /**
     * 获取异常堆栈信息（辅助方法：完善失败记录）
     */
    private String getStackTrace(Exception e) {
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement element : e.getStackTrace()) {
            sb.append(element.toString()).append("\n");
        }
        return sb.toString();
    }

    // ------------------- 管理员后台操作接口（新增） -------------------
    /**
     * 管理员处理失败通知（供后台调用）
     * @param recordId 通知记录ID
     * @param handleUser 处理人账号
     * @param handleStatus 处理状态（已处理/忽略）
     * @param handleRemark 处理备注
     */
    @Transactional
    public void handleFailedNotification(Long recordId, String handleUser, String handleStatus, String handleRemark) {
        TongzhijiluEntity record = tongzhijiluService.selectById(recordId);
        if (record != null) {
            record.setHandleStatus(handleStatus);
            record.setHandleUser(handleUser);
            record.setHandleTime(new Date());
            record.setHandleRemark(handleRemark);
            // 标记为已处理后，清空重试时间（停止重试）
            if ("已处理".equals(handleStatus) || "忽略".equals(handleStatus)) {
                record.setXiacichongshishijian(null);
            }
            tongzhijiluService.updateById(record);
        }
    }

    /**
     * 管理员查询待处理的失败通知（供后台调用）
     */
    public List<TongzhijiluEntity> getUnHandledFailedNotifications() {
        List<String> strings = new ArrayList<>(Arrays.asList("未处理","需处理"));
        return tongzhijiluService.selectList(
                new EntityWrapper<TongzhijiluEntity>()
                        .eq("fasongzhuangtai", "失败")
                        .eq("chongshicishu", 3) // 达到最大重试次数
                        .in("handleStatus", strings)
                        .orderBy("fasongshijian", false) // 按发送时间倒序
        );
    }
}