# pyext/comm.py —— 通信：发短信 / 直接拨号
# 依赖 Kotlin 侧 CommApi（bridge.comm，调用方向：Python → Kotlin）
from pyassist import _bridge


def _comm():
    return _bridge.get_bridge().comm


def send_sms(phone, text):
    """发送短信；返回 "ok" 表示成功，"no_permission" 表示无短信权限，
    其余字符串为异常信息 —— 调用方自行判断结果"""
    return _comm().sendSms(phone, text)


def call(phone):
    """直接拨打电话（ACTION_CALL，跳过拨号盘）；
    返回 "ok" / "no_permission" / 异常信息，调用方自行判断"""
    return _comm().call(phone)
