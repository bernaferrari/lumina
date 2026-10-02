#include <linux/landlock.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/stat.h>
#include <unistd.h>
#include <fcntl.h>
#include <cerrno>
#include <cstdio>
#include <filesystem>

static bool permit(int ruleset, const std::filesystem::path &path, uint64_t rights) {
  int fd = open(path.c_str(), O_PATH | O_CLOEXEC);
  if (fd < 0) return errno == ENOENT;
  struct stat info {};
  if (fstat(fd, &info) != 0) { close(fd); return false; }
  struct landlock_path_beneath_attr rule {};
  rule.parent_fd = fd;
  rule.allowed_access = rights;
  if (!S_ISDIR(info.st_mode) && !S_ISCHR(info.st_mode) && !S_ISBLK(info.st_mode)) {
    rule.allowed_access &= ~LANDLOCK_ACCESS_FS_IOCTL_DEV;
  }
  int result = syscall(SYS_landlock_add_rule, ruleset, LANDLOCK_RULE_PATH_BENEATH, &rule, 0);
  close(fd);
  if (result != 0) { std::fprintf(stderr, "landlock rule %s: ", path.c_str()); std::perror("add"); }
  return result == 0;
}

int main(int argc, char **argv) {
  if (argc < 2) return 2;
  // No inherited descriptor can bypass the per-process GPU restriction.
  if (syscall(SYS_close_range, 3, ~0U, 0) != 0) {
    std::perror("close inherited descriptors");
    return 1;
  }
  int abi = syscall(SYS_landlock_create_ruleset, nullptr, 0, LANDLOCK_CREATE_RULESET_VERSION);
  if (abi < 5) {
    std::fprintf(stderr, "GPU restriction unavailable; refusing to start Lumina native host\n");
    return 1;
  }
  const uint64_t rights = LANDLOCK_ACCESS_FS_READ_FILE | LANDLOCK_ACCESS_FS_WRITE_FILE | LANDLOCK_ACCESS_FS_IOCTL_DEV;
  struct landlock_ruleset_attr rules {};
  rules.handled_access_fs = rights;
  int ruleset = syscall(SYS_landlock_create_ruleset, &rules, sizeof(rules), 0);
  if (ruleset < 0) { std::perror("create landlock ruleset"); return 1; }
  try {
    for (const auto &entry : std::filesystem::directory_iterator("/")) {
      if (entry.path() == "/dev") continue;
      if (!permit(ruleset, entry.path(), rights)) return 1;
    }
    for (const char *device : {"/dev/null", "/dev/zero", "/dev/random", "/dev/urandom", "/dev/uinput", "/dev/snd", "/dev/shm", "/dev/pts", "/dev/tty"}) {
      if (!permit(ruleset, device, rights)) return 1;
    }
  } catch (const std::exception &error) {
    std::fprintf(stderr, "GPU restriction setup failed: %s\n", error.what());
    return 1;
  }
  if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0 ||
      syscall(SYS_landlock_restrict_self, ruleset, 0) != 0) {
    std::perror("enforce GPU restriction");
    return 1;
  }
  close(ruleset);
  int ordinary = open("/dev/null", O_RDWR | O_CLOEXEC);
  if (ordinary < 0) { std::perror("ordinary device check"); return 1; }
  close(ordinary);
  if (std::filesystem::exists("/dev/dri")) for (const auto &entry : std::filesystem::directory_iterator("/dev/dri")) {
    if (entry.is_directory()) continue;
    for (int mode : {O_RDONLY, O_RDWR}) {
      errno = 0;
      int gpu = open(entry.path().c_str(), mode | O_CLOEXEC);
      if (gpu >= 0 || errno != EACCES) {
        if (gpu >= 0) close(gpu);
        std::fprintf(stderr, "GPU restriction check failed; refusing to start Lumina native host\n");
        return 1;
      }
    }
  }
  std::fprintf(stderr, "Lumina native host process GPU access blocked; ordinary devices available\n");
  execv(argv[1], argv + 1);
  std::perror("execute restricted Lumina native host");
  return 1;
}
