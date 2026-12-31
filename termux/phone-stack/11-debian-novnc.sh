#!/bin/bash
# 11-debian-novnc.sh — DENTRO do Debian (root): usuario + XFCE + TigerVNC + noVNC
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
apt-get install -y xfce4 xfce4-terminal dbus-x11 sudo wget \
  tigervnc-standalone-server novnc websockify >> $L 2>&1 \
  && echo "[OK] xfce4-vnc-novnc" >> $M || echo "[FAIL] xfce4-vnc-novnc" >> $M
# senha VNC do usuario + xstartup
head -c 4 /dev/urandom | od -An -tx1 | tr -d ' ' | su - xfce-user -c 'mkdir -p ~/.vnc && vncpasswd -f > ~/.vnc/passwd && chmod 600 ~/.vnc/passwd'
su - xfce-user -c 'cat > ~/.vnc/xstartup <<EOF
#!/bin/sh
unset SESSION_MANAGER
unset DBUS_SESSION_BUS_ADDRESS
exec startxfce4
EOF
chmod +x ~/.vnc/xstartup'
echo "ALL_DONE_F3" >> $M
tail -5 $M
