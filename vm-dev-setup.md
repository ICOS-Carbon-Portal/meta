# Developing on a remote VM

This guide explains how to run the Carbon Portal development environment (the infrastructure containers, meta and data) on a remote Linux VM, while you write code on your own PC with VS Code. 

It works like a local setup: you edit files in your editor, sbt rebuilds and restarts the service on the VM, and you open the result in your browser at `http://localhost:9094/` (meta) or `http://localhost:9011/` (data).

This guide only covers what is different on a VM: SSH, port forwarding, VS Code, and the problems that come with them. 

## How it works

- **The code lives on the VM.** You edit it from your PC through VS Code's Remote-SSH extension, so there is nothing to sync.
- **Everything runs on the VM**: sbt, Node.js, Metals and the Docker containers.
- **Your browser reaches the services through SSH tunnels.** meta and data only listen on `127.0.0.1` on the VM, so they are never exposed to the network. A tunnel makes `localhost:<port>` on your PC reach the same port on the VM.
- **nginx is optional.** `http://localhost:9094/` and `http://localhost:9011/` work without it but you can use `https://metalocal.icos-cp.eu` and `https://datalocal.icos-cp.eu` if you prefer.

## Requirements

- A Linux VM that you can reach over SSH. Commands below are for Ubuntu/Debian.
- At least 16 GB of RAM. sbt, Metals and each service are separate JVMs.
- 40 GB or more of disk space actually available on `/` (see [Disk space](#check-the-disk-space)).
- Outbound internet access from the VM
- SSH access to the backup server, as described in [infrastructure: Setup ssh](https://github.com/ICOS-Carbon-Portal/infrastructure#setup-ssh).

---

## 1. Set up SSH from your PC

If you don't have a key yet, create one on your PC first:

```
ssh-keygen -t ed25519
```

Access to the VM is given by its admin: send them your **public** key (`~/.ssh/id_ed25519.pub`) and they install it on the VM.

Add an entry for the VM to `~/.ssh/config` on your **PC**:

```
Host cp-vm
    HostName <vm-host>
    User <your-user>
    IdentityFile ~/.ssh/id_ed25519
    ForwardAgent yes
    ServerAliveInterval 60
    LocalForward 9094 localhost:9094
    LocalForward 9011 localhost:9011
```

- Each `LocalForward` line opens a tunnel when you run `ssh cp-vm`.
- `ForwardAgent yes` lets the VM use the keys loaded on your PC, both for GitHub and for the backup server, so you don't need to copy private keys to the VM. Make sure your key is loaded on your PC: `ssh-add -l` should list it, otherwise run `ssh-add`.

Connect, and from now on always connect with this alias:

```
ssh cp-vm
```

Tunnels are only set up when a connection opens. After changing `LocalForward` lines, close the session and connect again.

## 2. Prepare the VM

Run everything below **on the VM**.

### Check the disk space

```
df -h /
lsblk
```

If `df` shows `/` much smaller than the disk in `lsblk`, the Ubuntu Server installer left part of the disk unallocated (it does this by default with LVM). Give it all to `/`:

```
sudo vgs
sudo lvextend -r -l +100%FREE /dev/ubuntu-vg/ubuntu-lv
df -h /
```

Check the logical volume name with `sudo lvs` if yours is different.

### Install the tools

Install tmux, so that sbt keeps running when you disconnect:

```
sudo apt install -y tmux
```

(Learn about tmux [here](https://www.howtogeek.com/671422/how-to-use-tmux-on-linux-and-why-its-better-than-screen/) or see the section talking about [tmux basics](#tmux-basics) later on)

### Raise the file watch limit

sbt's `~reStart`, Metals, gulp and the frontend watchers watch many files, and the default limit is too low for several projects at once:

```
echo "fs.inotify.max_user_watches=524288" | sudo tee /etc/sysctl.d/99-inotify.conf
sudo sysctl --system
```

## 3. Get the code

If you haven't already added your SSH key to your GitHub account, follow [these instructions](https://docs.github.com/en/authentication/connecting-to-github-with-ssh/adding-a-new-ssh-key-to-your-github-account).

With `ForwardAgent yes`, the VM uses your PC's GitHub key. Check it:

```
ssh -T git@github.com
```

`You've successfully authenticated, but GitHub does not provide shell access` means it works. Then clone the repositories next to each other:

```
cd ~
git clone git@github.com:ICOS-Carbon-Portal/infrastructure.git
git clone git@github.com:ICOS-Carbon-Portal/meta.git
git clone git@github.com:ICOS-Carbon-Portal/data.git
git config --global user.name "<Your Name>"
git config --global user.email "<your.email@example.com>"
```

## 4. Infrastructure containers

Be aware that **restoring backups needs the backup server alias on the VM.** The restore playbooks connect to the backup server by its SSH alias. Add the same `Host` block as on your PC to `~/.ssh/config` on the VM. Your key reaches it through agent forwarding.

Follow the [infrastructure README](https://github.com/ICOS-Carbon-Portal/infrastructure#getting-started) on the VM.

Check that the containers are up:

```
docker ps --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}'
```

## 5. Connect VS Code (or Codium)

1. On your PC, install the **Remote - SSH** extension.
2. `Ctrl+Shift+P`, Remote-SSH: Connect to Host…, `cp-vm`.
3. *File*, *Open Folder*, `~/meta` (or `~/data`). Use one VS Code window per repository, so that each has its own Metals.
4. Install the **Scala (Metals)** extension.
5. Accept Metals' *Import build* prompt. The first import takes a while.

The files you open and the integrated terminal are both on the VM.

## 6. Run meta and data

Start sbt inside tmux on the VM, with one window per service:

```
tmux new -s cp
```

Follow [meta: Information for developers](https://github.com/ICOS-Carbon-Portal/meta#information-for-developers) inside that window.

Press `Ctrl+b` then `c` to open a new tmux window, then follow [data: Information for developers](https://github.com/ICOS-Carbon-Portal/data#information-for-developers)

When the services are up, open them in the browser on your PC:

- meta: http://localhost:9094/
- data: http://localhost:9011/

### tmux basics

| Action | Keys |
|---|---|
| Detach (sbt keeps running) | `Ctrl+b` then `d` |
| Reattach after reconnecting | `tmux attach -t cp` |
| New window | `Ctrl+b` then `c` |
| Next window | `Ctrl+b` then `n` |
| Scroll back through output | `Ctrl+b` then `[`, then arrow keys or Page Up. Press `q` to leave |
| Search the output | In scroll mode, `Ctrl+s` (or `?` with vi keys), then `n` for the next match |

To scroll with the mouse wheel and keep a longer history, add this to `~/.tmux.conf`:

```
set -g mouse on
set -g history-limit 50000
```

Then run:

```
tmux source-file ~/.tmux.conf
```

With mouse mode on, hold `Shift` to select text with your terminal's normal selection.

## 7. (Optional) Use metalocal and datalocal

To open the services at `https://metalocal.icos-cp.eu` and `https://datalocal.icos-cp.eu`, as with a local setup, follow [infrastructure: Nginx](https://github.com/ICOS-Carbon-Portal/infrastructure#nginx), but do steps 1 to 4 *(`/etc/hosts`, certificates, nginx config, reload)* on your PC, and do step 5 *(the `metaHost`/`dataHost` settings)* **on the VM**.

---

## Troubleshooting

| Problem | Fix |
|---|---|
| `bind [127.0.0.1]:<port>: Address already in use` when connecting | Something on your PC already uses that port, often a local instance of the same service. Stop it, or forward to another local port: `LocalForward 19094 localhost:9094`, then open `http://localhost:19094/`. |
| `permission denied` on `/var/run/docker.sock` | Run `sudo usermod -aG docker $USER`, then run `newgrp docker`. |
| sbt can't resolve dependencies | The VM must reach `repo.icos-cp.eu`. Check for a proxy or firewall: `curl -I https://repo.icos-cp.eu/`. |
| `502 Bad Gateway` on `metalocal` / `datalocal` | nginx on your PC can't reach the port. Check that the SSH session or VS Code is connected, and that the service is up: `curl -I http://127.0.0.1:9094/` on the VM. |