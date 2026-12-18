use std::{
    ffi::OsStr,
    fs::File,
    io,
    mem::{size_of, zeroed},
    os::windows::{
        ffi::OsStrExt,
        io::{AsRawHandle, FromRawHandle, OwnedHandle},
    },
    path::Path,
    ptr::{null, null_mut},
    time::{Duration, Instant},
};
use windows_sys::Win32::{
    Foundation::{
        GENERIC_READ, GENERIC_WRITE, HANDLE, HANDLE_FLAG_INHERIT, INVALID_HANDLE_VALUE,
        SetHandleInformation, WAIT_OBJECT_0, WAIT_TIMEOUT,
    },
    Security::SECURITY_ATTRIBUTES,
    Storage::FileSystem::{CreateFileW, FILE_ATTRIBUTE_NORMAL, OPEN_ALWAYS, OPEN_EXISTING},
    System::{
        JobObjects::{
            AssignProcessToJobObject, CreateJobObjectW, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
            JOBOBJECT_BASIC_ACCOUNTING_INFORMATION, JOBOBJECT_EXTENDED_LIMIT_INFORMATION,
            JobObjectBasicAccountingInformation, JobObjectExtendedLimitInformation,
            QueryInformationJobObject, SetInformationJobObject, TerminateJobObject,
        },
        Pipes::{CreatePipe, PeekNamedPipe},
        Threading::{
            CREATE_NO_WINDOW, CREATE_SUSPENDED, CREATE_UNICODE_ENVIRONMENT, CreateProcessW,
            DeleteProcThreadAttributeList, EXTENDED_STARTUPINFO_PRESENT,
            InitializeProcThreadAttributeList, PROC_THREAD_ATTRIBUTE_HANDLE_LIST,
            PROCESS_INFORMATION, ResumeThread, STARTF_USESTDHANDLES, STARTUPINFOEXW,
            TerminateProcess, UpdateProcThreadAttribute, WaitForSingleObject,
        },
    },
};

fn wide(value: &OsStr) -> Vec<u16> {
    value.encode_wide().chain([0]).collect()
}

fn raw(handle: &OwnedHandle) -> HANDLE {
    handle.as_raw_handle()
}

fn success(result: i32) -> io::Result<()> {
    if result == 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

// SAFETY: The caller transfers ownership of a previously unowned Win32 handle.
unsafe fn owned(handle: HANDLE) -> io::Result<OwnedHandle> {
    if handle.is_null() || handle == INVALID_HANDLE_VALUE {
        Err(io::Error::last_os_error())
    } else {
        Ok(unsafe { OwnedHandle::from_raw_handle(handle) })
    }
}

fn inheritable() -> SECURITY_ATTRIBUTES {
    SECURITY_ATTRIBUTES {
        nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
        lpSecurityDescriptor: null_mut(),
        bInheritHandle: 1,
    }
}

pub fn lock(path: &Path) -> io::Result<OwnedHandle> {
    // Deny sharing while this instance owns the workspace lock. A crash releases the handle.
    unsafe {
        owned(CreateFileW(
            wide(path.as_os_str()).as_ptr(),
            GENERIC_READ | GENERIC_WRITE,
            0,
            null(),
            OPEN_ALWAYS,
            FILE_ATTRIBUTE_NORMAL,
            null_mut(),
        ))
    }
}

fn pipe(parent_reads: bool) -> io::Result<(OwnedHandle, OwnedHandle)> {
    let (mut reader, mut writer) = (null_mut(), null_mut());
    unsafe {
        success(CreatePipe(&mut reader, &mut writer, &inheritable(), 0))?;
        let reader = owned(reader)?;
        let writer = owned(writer)?;
        let parent = if parent_reads {
            raw(&reader)
        } else {
            raw(&writer)
        };
        success(SetHandleInformation(parent, HANDLE_FLAG_INHERIT, 0))?;
        Ok((reader, writer))
    }
}

struct Attributes {
    // Win32 requires aligned writable storage for its opaque list.
    storage: Vec<usize>,
}

impl Attributes {
    fn new() -> io::Result<Self> {
        let mut bytes = 0;
        unsafe {
            InitializeProcThreadAttributeList(null_mut(), 1, 0, &mut bytes);
            let mut storage = vec![0usize; bytes.div_ceil(size_of::<usize>())];
            success(InitializeProcThreadAttributeList(
                storage.as_mut_ptr().cast(),
                1,
                0,
                &mut bytes,
            ))?;
            Ok(Self { storage })
        }
    }
}

impl Drop for Attributes {
    fn drop(&mut self) {
        unsafe { DeleteProcThreadAttributeList(self.storage.as_mut_ptr().cast()) };
    }
}

pub struct Child {
    pub input: Option<File>,
    pub output: File,
    job: OwnedHandle,
    process: OwnedHandle,
}

impl Child {
    pub fn start(java: &Path, jar: &Path) -> io::Result<Self> {
        let application = wide(java.as_os_str());
        let mut command = Vec::new();
        // Windows filenames cannot contain a literal quote. Both arguments are filenames.
        for (path, prefix) in [(java, "\""), (jar, "\" -jar \"")] {
            command.extend(prefix.encode_utf16());
            command.extend(path.as_os_str().encode_wide());
        }
        command.extend("\" --desktop-core\0".encode_utf16());
        let mut environment = Vec::new();
        let mut variables: Vec<_> = std::env::vars_os().collect();
        variables.sort_by_key(|(name, _)| name.to_string_lossy().to_ascii_uppercase());
        for (name, value) in variables {
            match name.to_string_lossy().to_ascii_uppercase().as_str() {
                "JAVA_TOOL_OPTIONS" | "_JAVA_OPTIONS" | "JDK_JAVA_OPTIONS" => continue,
                _ => {}
            }
            environment.extend(name.encode_wide());
            environment.push(u16::from(b'='));
            environment.extend(value.encode_wide());
            environment.push(0);
        }
        environment.push(0);
        unsafe { Self::spawn(&application, &mut command, &environment) }
    }

    // SAFETY: application, command and environment must be NUL-terminated UTF-16 buffers that
    // stay alive for the duration of the call.
    unsafe fn spawn(application: &[u16], command: &mut [u16], environment: &[u16]) -> io::Result<Self> {
        let (stdin_child, stdin_host) = pipe(false)?;
        let (stdout_host, stdout_child) = pipe(true)?;
        // All handles placed in the child list are inheritable, while the job and host ends are not.
        unsafe {
            let stderr = owned(CreateFileW(
                wide(OsStr::new("NUL")).as_ptr(),
                GENERIC_WRITE,
                3,
                &inheritable(),
                OPEN_EXISTING,
                FILE_ATTRIBUTE_NORMAL,
                null_mut(),
            ))?;
            let job = owned(CreateJobObjectW(null(), null()))?;
            let mut limits: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = zeroed();
            limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            success(SetInformationJobObject(
                raw(&job),
                JobObjectExtendedLimitInformation,
                (&limits as *const JOBOBJECT_EXTENDED_LIMIT_INFORMATION).cast(),
                size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
            ))?;

            let mut attributes = Attributes::new()?;
            let handles = [raw(&stdin_child), raw(&stdout_child), raw(&stderr)];
            let list = attributes.storage.as_mut_ptr().cast();
            success(UpdateProcThreadAttribute(
                list,
                0,
                PROC_THREAD_ATTRIBUTE_HANDLE_LIST as usize,
                handles.as_ptr().cast(),
                size_of::<[HANDLE; 3]>(),
                null_mut(),
                null_mut(),
            ))?;
            let mut startup: STARTUPINFOEXW = zeroed();
            startup.StartupInfo.cb = size_of::<STARTUPINFOEXW>() as u32;
            startup.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
            startup.StartupInfo.hStdInput = handles[0];
            startup.StartupInfo.hStdOutput = handles[1];
            startup.StartupInfo.hStdError = handles[2];
            startup.lpAttributeList = list;
            let mut spawned: PROCESS_INFORMATION = zeroed();
            success(CreateProcessW(
                application.as_ptr(),
                command.as_mut_ptr(),
                null(),
                null(),
                1,
                EXTENDED_STARTUPINFO_PRESENT
                    | CREATE_SUSPENDED
                    | CREATE_NO_WINDOW
                    | CREATE_UNICODE_ENVIRONMENT,
                environment.as_ptr().cast(),
                null(),
                &startup.StartupInfo,
                &mut spawned,
            ))?;
            let process = owned(spawned.hProcess)?;
            let thread = owned(spawned.hThread)?;
            if let Err(error) = success(AssignProcessToJobObject(raw(&job), raw(&process))) {
                TerminateProcess(raw(&process), 1);
                WaitForSingleObject(raw(&process), 5000);
                return Err(error);
            }
            if ResumeThread(raw(&thread)) == u32::MAX {
                return Err(io::Error::last_os_error());
            }
            Ok(Self {
                process,
                job,
                input: Some(File::from(stdin_host)),
                output: File::from(stdout_host),
            })
        }
    }


    pub fn exited(&self) -> io::Result<bool> {
        match unsafe { WaitForSingleObject(raw(&self.process), 0) } {
            WAIT_OBJECT_0 => Ok(true),
            WAIT_TIMEOUT => Ok(false),
            _ => Err(io::Error::last_os_error()),
        }
    }

    pub fn available(&self) -> io::Result<u32> {
        let mut count = 0;
        unsafe {
            success(PeekNamedPipe(
                self.output.as_raw_handle(),
                null_mut(),
                0,
                null_mut(),
                &mut count,
                null_mut(),
            ))?;
        }
        Ok(count)
    }

    pub fn active(&self) -> io::Result<u32> {
        unsafe {
            let mut info: JOBOBJECT_BASIC_ACCOUNTING_INFORMATION = zeroed();
            success(QueryInformationJobObject(
                raw(&self.job),
                JobObjectBasicAccountingInformation,
                (&mut info as *mut JOBOBJECT_BASIC_ACCOUNTING_INFORMATION).cast(),
                size_of::<JOBOBJECT_BASIC_ACCOUNTING_INFORMATION>() as u32,
                null_mut(),
            ))?;
            Ok(info.ActiveProcesses)
        }
    }

    pub fn reclaim(&mut self, grace: Duration) -> io::Result<()> {
        self.input.take();
        let graceful = Instant::now() + grace;
        while self.active()? != 0 && Instant::now() < graceful {
            std::thread::sleep(Duration::from_millis(25));
        }
        if self.active()? == 0 {
            return Ok(());
        }
        unsafe {
            success(TerminateJobObject(raw(&self.job), 1))?;
        }
        let limit = Instant::now() + Duration::from_secs(5);
        while self.active()? != 0 {
            if Instant::now() >= limit {
                return Err(io::Error::new(io::ErrorKind::TimedOut, "Job did not drain"));
            }
            std::thread::sleep(Duration::from_millis(25));
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reclaim_terminates_job_processes_and_drains_accounting() {
        let program = Path::new(r"C:/Windows/System32/ping.exe");
        if !program.is_file() {
            println!("ping.exe unavailable; skipping Job Object reclaim test");
            return;
        }
        let application = wide(program.as_os_str());
        let mut command: Vec<u16> = format!("\"{}\" -n 60 127.0.0.1\0", program.display())
            .encode_utf16()
            .collect();
        let environment = [0u16];
        let mut child = unsafe { Child::spawn(&application, &mut command, &environment) }
            .expect("spawn test process in Job Object");
        assert!(child.active().unwrap() >= 1, "job must account the spawned process");
        assert!(!child.exited().unwrap(), "ping must still be running");
        child.reclaim(Duration::from_millis(50)).expect("reclaim must terminate the job");
        assert_eq!(child.active().unwrap(), 0, "job must report no active processes");
        let deadline = Instant::now() + Duration::from_secs(3);
        while !child.exited().unwrap() {
            assert!(Instant::now() < deadline, "terminated process must be signalled");
            std::thread::sleep(Duration::from_millis(10));
        }
        assert!(child.input.is_none(), "reclaim must drop the child's stdin pipe");
        child.reclaim(Duration::ZERO).expect("reclaim must be idempotent");
    }
}
