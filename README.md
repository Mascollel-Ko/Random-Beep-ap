# Random Beep 0.0.1

배드민턴 반응 훈련용 숫자 콜 Android 앱입니다.

- 짧은 Split 비프 뒤, 설정한 지연 후 한국어 TTS 숫자 재생
- 기본 간격과 정규분포 랜덤 폭 설정
- 숫자 범위, 타이머, 음량 설정
- 프리셋 저장·불러오기·덮어쓰기·삭제
- 마지막 사용 설정을 자동 저장하고 앱 재실행·기기 재부팅 후 복원

## 빌드

Android SDK 35와 JDK 17이 필요합니다.

```powershell
.\gradlew.bat assembleDebug
```

APK는 `app/build/outputs/apk/debug/app-debug.apk`에 생성됩니다.
