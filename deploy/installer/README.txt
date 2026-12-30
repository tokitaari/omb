Open Message Bridge - installer for RHEL, Rocky Linux and AlmaLinux (version 8, 9 and 10), Ubuntu 26.04 LTS
and Kubernetes

On the bridge host:
  sudo ./omb-install check
  sudo ./omb-install install
  sudo ./omb-install status

Update from the archive of the new version, and remove:
  sudo ./omb-install update
  sudo ./omb-install uninstall

From an admin computer (Mac or Linux with Python 3.9 or later and ssh):
  ./omb-install install --host bridge01.example.com --user admin

On Kubernetes (a computer with Python 3.9 or later, helm 3.8 or later, kubectl and a context):
  ./omb-install check --kubernetes
  ./omb-install install --kubernetes
  ./omb-install update --kubernetes

Without questions: copy answers-example.ini, change it, and run
  sudo ./omb-install install --answers my-answers.ini --yes

HTTPS: the installer makes a self-signed certificate, or it uses your own certificate ([web] certificate
and certificate-key in the answer file).

Your own logo, colors and texts in the web UI: copy the folder branding-example, change it, and set
[branding] folder in the answer file.

Guide: https://github.com/tokitaari/omb/blob/main/docs/installation-guide.md

Licenses: Open Message Bridge has the Apache License 2.0 (LICENSE, NOTICE). The Ansible collections
containers.podman and ansible.posix in ansible_collections/ have the GNU General Public License 3.0
or later (their COPYING files). The images of the offline archive have their own license files.
