# v1.0.10 검증 기록

## 소스와 APK

2026-12-01에 앱 소스 `b6757444d7b12abe23abadaa3dc003f8262176f9`에서 `com.poyal.yeobaek`의 최적화 release APK를 만들었습니다. APK 내부의 커밋, versionName `1.0.10`, versionCode `16`, minSdk 30, targetSdk 36을 확인했습니다.

| 배포 파일 | 바이트 | SHA-256 |
| --- | ---: | --- |
| yeobaek-1.0.10.apk | 75,275,840 | `ea79df060b67861c0dbabea3b336d6581ec16c38a6416c80a8e905da6d729708` |
| yeobaek-1.0.10.sha256 | 85 | `e51c463f8b8e3f149e7ed136f83129a73206595d91eb1bc2356504750bd1ef5f` |

직전 공개 v1.0.9와 후보의 APK v2 서명 인증서 SHA-256은 모두 `5ad108f18a7477f91a281b4feb26301a14247e59440607c5f7710582ac92fd48`입니다. 16 KiB ZIP 정렬과 포함된 64비트 네이티브 라이브러리의 ELF LOAD 정렬을 검사했습니다.

## 패키지 점검

- 공식 Android JNI 래퍼 커밋 `94fbf25e0b280eb2310a839ea64d83793c9f2438`과 하위 모듈을 고정했습니다. NDK 30.0.16248370과 CMake 3.22.1로 빌드한 arm64-v8a, armeabi-v7a, x86, x86_64의 최종 APK 라이브러리에서 모두 libarchive 3.8.11을 확인했습니다. [압축 엔진 소스](https://github.com/libarchive/libarchive/tree/03036ffa409a2aa1c5bbad35be2202641a040fda) · [Android JNI와 하위 모듈](https://github.com/zhanghai/libarchive-android/tree/94fbf25e0b280eb2310a839ea64d83793c9f2438)
- release 런타임의 외부 Maven 좌표 189개와 고정 Python 도구 3개를 공개 OSV 자료와 로컬에서 대조했습니다. 조회 시점의 버전 일치 공지는 0건입니다. jsoup 1.24.1, Guava 33.8.0-android, PDFium Android 래퍼 2.0.1과 호스트 Pillow 13.0.0을 확인했습니다. PDFium 본체 `libpdfium.so`의 네 ABI별 바이트는 v1.0.9와 같으며 Chromium 원본 리비전별 CVE 판정은 미확인입니다. [OSV 데이터](https://google.github.io/osv.dev/data/) · [PDFium Android 2.0.1](https://github.com/johngray1965/PdfiumAndroidKt/tree/2.0.1)
- Windows, JDK 17, AGP 8.13.2, Kotlin 2.2.21, Gradle 8.14.8을 사용했습니다. 공식 SHA-256과 Wrapper JAR·배포 ZIP을 대조하고, Maven 산출물 체크섬을 고정한 뒤 오프라인 엄격 검증으로 빌드했습니다. [Gradle 체크섬](https://gradle.org/release-checksums/)

## 실행한 검사

앱 정보 화면의 버전 문구를 바로잡기 전 후보는 `0e5e8f1`입니다. 두 release APK의 네이티브 라이브러리 20개는 SHA-256이 각각 같습니다. 최종 APK의 DEX에서 PDF 래퍼와 압축 엔진의 새 표기를 확인했습니다.

| 환경 | 범위와 결과 |
| --- | --- |
| Windows | 앱 release 단위 검사 64/64, TXT 코어 9/9, Python 검사 도구 16/16 통과. 실제 스트림 크기와 남길 공간의 경계에서 복사가 중단되고 이미 확정된 캐시가 보존됐습니다. release Lint 오류 0건, 경고 63건. |
| Android 11·16, x86_64, debug | OS별 18/18 통과. PDF 렌더링·검색·취소, EPUB 해석, ZIP·RAR4·RAR5·solid 7z 읽기, 백업 거절과 기존 저널 복구를 확인했습니다. 각 기기에서 합성 원본 44개의 SHA-256이 검사 전후 같았습니다. |
| Android 11, x86_64, 표시 수정 전 release | 7/7 통과. 실제 폴더 선택기로 연결하고 해제해 미사용 권한 반납, 책이 참조하는 권한 보존, 마지막 기록 삭제 후 권한 반납을 확인했습니다. 외부 읽기 권한의 회수·재부여, 취소, 압축 이미지, 네 형식 백업의 새 설치 복원과 중복 가져오기를 검사했습니다. PDF 프로세스가 3357에서 3512로 바뀐 뒤 60쪽과 책갈피가 복원됐습니다. 설정의 캐시 정리로 생성된 폴더 미리보기 PNG가 1개에서 0개가 됐습니다. |
| Android 16, x86_64, 표시 수정 전 release 덮어 설치 | 공개 v1.0.9에서 네 형식의 책·위치·책갈피를 하나씩 만든 뒤 같은 앱 ID로 덮어 설치했습니다. 첫 실행 전에 Room 스키마 5의 전체 저장 상태, 설정 및 SAF 읽기 권한이 동일했습니다. 후보에서 네 형식을 열고 OS를 재부팅한 뒤 책 ID, 인코딩·본문 버전, 위치·책갈피, 시작 폴더·권한과 합성 원본을 다시 확인했습니다. |

최종 APK로 Android 11(x86_64, 1080×2400, 420dpi)에서도 v1.0.9 → v1.0.10 덮어 설치 전후를 대조했습니다. 설치 직후 스키마 5의 Room 상태와 DataStore 파일, OS의 SAF 권한이 동일했습니다. 실제 재부팅 뒤 네 형식의 위치·책갈피, TXT 책별 글자 크기 19sp와 다크 테마가 유지됐습니다. 부팅 ID는 `4f84022b-cffc-406b-975b-9e71573ba002`에서 `8934b41e-187a-4eaf-9eff-71d89ef7bbdd`로 바뀌었습니다.

최종 APK로 Android 11에서 1·10·50·100MiB 합성 TXT 열기, 상하 스크롤, 80% 위치 이동, 101MiB 초과 거절과 긴 문단·빈 줄·결합문자 처리를 검사했습니다. 7개 문서의 열기 시간을 기록했고 1·10·50·100MiB는 각각 1.905초, 3.293초, 7.950초, 14.079초였습니다. 같은 실행에서 100MiB 첫 화면까지 Android gfxinfo에 누적된 3,697프레임은 P50 27ms, P95 73ms, P99 113ms였습니다. 앞서 연 문서의 프레임을 포함한 에뮬레이터 측정값입니다.

Android 16 최종 APK의 권한 반납, 외부 파일 열기·취소, 압축 형식, 네 형식 백업, PDF 프로세스 복원 7개도 통과했습니다. PDF 읽기 프로세스가 4725에서 4870으로 교체된 뒤 60쪽과 책갈피가 복원됐습니다.

같은 Android 16 APK에서 앱 정보·업데이트 화면을 밝게·어둡게, 글자 배율 1.0·2.0으로 열고 뒤로 가기를 검사했습니다. 합쳐 실행한 첫 검사에서는 직전 PDF 복원 확인창이 열린 상태에서 검사기가 설정 버튼을 먼저 기다려 1건이 시간 초과됐습니다. 합성 앱 데이터로 새로 시작해 해당 검사 1/1이 통과했습니다. 선행 후보에서는 TXT 되돌리기, PDF 확대·회전, EPUB 검색, 형식·책별 설정 4/4도 통과했습니다.

Android 16 재부팅 직후 첫 UI 검사는 시험 기기의 System UI 응답 지연 대화상자가 앱 위를 가려 시간 초과됐습니다. 동일한 설치와 부팅 세션에서 대화상자를 닫고 해당 검사를 다시 실행해 통과했습니다. 실제 부팅 ID는 `d2e3c056-bf77-4c67-b73a-b6ccd8124542`에서 `6f14aa13-54a0-4312-8166-d9090e0142ce`로 바뀌었습니다.

ARM 실기기, 16 KiB 페이지 OS 실행, 제조사별 문서 공급자, TalkBack 실제 발화, 기기 저장 공간의 실제 고갈은 이번 실행에서 확인하지 않았습니다.
