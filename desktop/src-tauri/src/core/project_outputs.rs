use super::{client::random_hex, materials::open_default_document};
use std::{
    fs::{self, OpenOptions},
    io::{Read, Write},
    os::windows::fs::MetadataExt,
    path::{Component, Path, PathBuf, Prefix},
};
use windows::{
    Win32::{
        Foundation::HWND,
        System::Com::{
            CLSCTX_INPROC_SERVER, COINIT_APARTMENTTHREADED, CoCreateInstance, CoInitializeEx,
            CoTaskMemFree, CoUninitialize,
        },
        UI::Shell::{FOS_FORCEFILESYSTEM, FOS_PATHMUSTEXIST, FOS_PICKFOLDERS, FileOpenDialog, IFileOpenDialog, SIGDN_FILESYSPATH},
    },
    core::w,
};

const OUTPUT: &str = "知隙输出";
const EXPORTS: &str = "导出";
const OWNER: &str = ".knowrift-project";
const UNSAFE: &str = "PROJECT_OUTPUT_UNAVAILABLE";
const CONFLICT: &str = "PROJECT_OUTPUT_ALREADY_USED";

pub struct Selection {
    pub token: String,
    pub path: PathBuf,
    pub created: Option<(String,String)>,
}

pub fn pick(owner: isize) -> Result<Option<Selection>, String> {
    struct Apartment;
    impl Drop for Apartment {
        fn drop(&mut self) { unsafe { CoUninitialize() } }
    }
    use std::ffi::c_void;
    unsafe {
        CoInitializeEx(None, COINIT_APARTMENTTHREADED).ok().map_err(|_| "FOLDER_PICKER_UNAVAILABLE")?;
        let _apartment = Apartment;
        let dialog: IFileOpenDialog = CoCreateInstance(&FileOpenDialog,None,CLSCTX_INPROC_SERVER)
            .map_err(|_| "FOLDER_PICKER_UNAVAILABLE")?;
        dialog.SetOptions(FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST)
            .and_then(|_| dialog.SetTitle(w!("选择项目文件夹")))
            .map_err(|_| "FOLDER_PICKER_UNAVAILABLE")?;
        if let Err(error) = dialog.Show(Some(HWND(owner as *mut c_void))) {
            return if error.code().0 as u32 == 0x800704c7 { Ok(None) } else { Err("FOLDER_PICKER_UNAVAILABLE".into()) };
        }
        let raw = dialog.GetResult().and_then(|item| item.GetDisplayName(SIGDN_FILESYSPATH))
            .map_err(|_| "FOLDER_PICKER_UNAVAILABLE")?;
        let path = raw.to_string();
        CoTaskMemFree(Some(raw.0.cast()));
        let path = PathBuf::from(path.map_err(|_| UNSAFE)?);
        prepare(&path,None)?;
        Ok(Some(Selection { token:random_hex::<16>()?, path, created:None }))
    }
}

fn safe_root(path: &Path) -> Result<PathBuf,String> {
    if !matches!(path.components().next(), Some(Component::Prefix(p)) if matches!(p.kind(),Prefix::Disk(_))) {
        return Err(UNSAFE.into());
    }
    let root=fs::canonicalize(path).map_err(|_| UNSAFE)?;
    if !matches!(root.components().next(), Some(Component::Prefix(p)) if matches!(p.kind(),Prefix::VerbatimDisk(_))) {
        return Err(UNSAFE.into());
    }
    if !root.is_dir() { return Err(UNSAFE.into()); }
    Ok(root)
}

fn directory(path: &Path, create: bool) -> Result<(),String> {
    if create {
        match fs::create_dir(path) {
            Ok(()) => {}
            Err(e) if e.kind()==std::io::ErrorKind::AlreadyExists => {}
            Err(_) => return Err(UNSAFE.into()),
        }
    }
    let meta=fs::symlink_metadata(path).map_err(|_| UNSAFE)?;
    if !meta.is_dir() || meta.file_attributes() & 0x400 != 0
        || fs::canonicalize(path).map_err(|_| UNSAFE)? != path {
        return Err(UNSAFE.into());
    }
    Ok(())
}

fn valid_id(id: &str) -> bool {
    id.len()==36 && id.bytes().enumerate().all(|(i,b)| {
        if [8,13,18,23].contains(&i) { b==b'-' } else { b.is_ascii_hexdigit() }
    })
}

fn plain_text(path: &Path, limit: u64) -> Result<String,String> {
    let info=fs::symlink_metadata(path).map_err(|_| UNSAFE)?;
    if !info.is_file() || info.file_attributes() & 0x400 != 0 || info.len()>limit {
        return Err(UNSAFE.into());
    }
    let mut text=String::new();
    fs::File::open(path).and_then(|f| f.take(limit+1).read_to_string(&mut text)).map_err(|_| UNSAFE)?;
    if text.len() as u64 > limit { return Err(UNSAFE.into()); }
    Ok(text)
}

pub fn prepare(path: &Path, project: Option<&str>) -> Result<(),String> {
    let output=safe_root(path)?.join(OUTPUT);
    match fs::symlink_metadata(&output) {
        Err(error) if error.kind()==std::io::ErrorKind::NotFound => Ok(()),
        Err(_) => Err(UNSAFE.into()),
        Ok(_) => {
            directory(&output,false)?;
            if let Some(project)=project {
                if plain_text(&output.join(OWNER),64).is_ok_and(|owner|owner==project) { return Ok(()); }
            }
            if fs::read_dir(&output).map_err(|_| UNSAFE)?.next().is_some() { Err(CONFLICT.into()) }
            else { Ok(()) }
        },
    }
}

pub fn bind(workspace: &Path, project: &str, path: &Path) -> Result<(),String> {
    if !valid_id(project) { return Err(UNSAFE.into()); }
    let root=safe_root(path)?;
    let output=root.join(OUTPUT);
    directory(&output,true)?;
    let owner=output.join(OWNER);
    match fs::symlink_metadata(&owner) {
        Ok(_) => {
            if plain_text(&owner,64)?!=project { return Err(CONFLICT.into()); }
        }
        Err(e) if e.kind()==std::io::ErrorKind::NotFound => {
            if fs::read_dir(&output).map_err(|_| UNSAFE)?.next().is_some() { return Err(CONFLICT.into()); }
            OpenOptions::new().create_new(true).write(true).open(&owner)
                .and_then(|mut file| { file.write_all(project.as_bytes())?; file.sync_all() }).map_err(|_| UNSAFE)?;
        }
        Err(_) => return Err(UNSAFE.into()),
    }
    directory(&output.join(EXPORTS),true)?;
    let workspace=fs::canonicalize(workspace).map_err(|_| UNSAFE)?;
    let bindings=workspace.join("project-output");
    directory(&bindings,true)?;
    let registry=bindings.join(format!("{project}.path"));
    // Save an ordinary DOS path for the Java core. The drive was checked after resolution above.
    let canonical=root.to_str().and_then(|p|p.strip_prefix(r"\\?\")).ok_or(UNSAFE)?;
    match fs::symlink_metadata(&registry) {
        Ok(_) if plain_text(&registry,131072)?==canonical => return Ok(()),
        Ok(_) => return Err(CONFLICT.into()),
        Err(e) if e.kind()==std::io::ErrorKind::NotFound => {}
        Err(_) => return Err(UNSAFE.into()),
    }
    let pending=bindings.join(format!(".{}.tmp",random_hex::<16>()?));
    let result=(|| {
        let mut file=OpenOptions::new().create_new(true).write(true).open(&pending).map_err(|_| UNSAFE)?;
        file.write_all(canonical.as_bytes()).and_then(|_| file.sync_all()).map_err(|_| UNSAFE)?;
        drop(file);
        fs::rename(&pending,&registry).map_err(|_| UNSAFE)?;
        Ok(())
    })();
    let _=fs::remove_file(&pending);
    result
}

pub fn view(workspace: &Path, project: &str, open: bool) -> Result<Option<String>,String> {
    if !valid_id(project) { return Err(UNSAFE.into()); }
    let workspace=fs::canonicalize(workspace).map_err(|_| UNSAFE)?;
    let bindings=workspace.join("project-output");
    if !bindings.exists() { return Ok(None); }
    directory(&bindings,false)?;
    let registry=bindings.join(format!("{project}.path"));
    if !registry.exists() { return Ok(None); }
    let base=plain_text(&registry,131072)?;
    let path=Path::new(&base).join(OUTPUT);
    if open {
        let resolved=safe_root(Path::new(&base))?.join(OUTPUT);
        directory(&resolved,false)?;
        if plain_text(&resolved.join(OWNER),64)?!=project { return Err(CONFLICT.into()); }
        open_default_document(&path).map_err(|_| UNSAFE)?;
    }
    Ok(Some(path.to_string_lossy().into_owned()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn output_binding_is_project_owned_and_persists() {
        let root=std::env::temp_dir().join(format!("knowrift-output-{}",random_hex::<16>().unwrap()));
        let workspace=root.join("workspace");
        let source=root.join("资料");
        fs::create_dir_all(&workspace).unwrap();
        fs::create_dir(&source).unwrap();
        fs::write(source.join("原件.md"),"原件").unwrap();
        let id="10000000-0000-0000-0000-000000000001";
        let other="10000000-0000-0000-0000-000000000002";
        assert_eq!(view(&workspace,id,false).unwrap(),None);
        bind(&workspace,id,&source).unwrap();
        bind(&workspace,id,&source).unwrap();
        assert!(view(&workspace,id,false).unwrap().unwrap().ends_with(r"资料\知隙输出"));
        assert_eq!(bind(&workspace,other,&source),Err(CONFLICT.into()));
        assert!(source.join(OUTPUT).join(EXPORTS).is_dir());
        assert_eq!(fs::read_to_string(source.join("原件.md")).unwrap(),"原件");
        // Leave the small isolated fixture available for investigation.
    }
}
