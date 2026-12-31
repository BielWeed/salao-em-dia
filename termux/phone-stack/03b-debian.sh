#!/bin/bash
# 03b-debian.sh — DENTRO do Debian (root): usuário + XFCE
M=/root/.markers
L=/root/install-debian.log
id xfce-user >/dev/null 2>&1 || useradd -m -s /bin/bash xfce-user
# senha sorteada na hora: o acesso de administrador nao usa senha (sudoers abaixo)
echo "xfce-user:$(head -c 18 /dev/urandom | od -An -tx1 | tr -d ' \n')" | chpasswd
echo "xfce-user ALL=(ALL) NOPASSWD:ALL" > /etc/sudoers.d/xfce-user
chmod 440 /etc/sudoers.d/xfce-user
export DEBIAN_FRONTEND=noninteractive LANG=C.UTF-8
echo 'keyboard-configuration keyboard-configuration/layoutcode select us' | debconf-set-selections 2>/dev/null
apt-get update >> $L 2>&1 && echo "[OK] apt-update" >> $M || echo "[FAIL] apt-update" >> $M
apt-get install -y xfce4 xfce4-terminal dbus-x11 sudo wget >> $L 2>&1 && echo "[OK] xfce4" >> $M || echo "[FAIL] xfce4" >> $M
echo "ALL_DONE_F3" >> $M
tail -5 $M
