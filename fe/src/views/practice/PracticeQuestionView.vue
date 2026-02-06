<script setup>
import { ref, computed, onMounted, onBeforeUnmount, watch, nextTick } from 'vue'
import okkulSvg from '@/assets/images/okkul.svg'
import { useRoute, useRouter } from "vue-router";
import { practicesApi, surveysApi } from "@/api";
import { useAuthStore } from "@/stores/auth";

const route = useRoute();
const router = useRouter();
const authStore = useAuthStore();
const userId = computed(() => authStore.user?.id);

// ============================================
// Refactored State
// ============================================
const practiceIdRef = ref(null); // API로부터 받은 현재 연습 세션 ID
let pollInterval = null; // 피드백 폴링을 위한 인터벌 ID

// Hybrid STT States
const whisperTranscript = ref(""); // Whisper 확정 텍스트
const tempTranscript = ref("");    // Web Speech Final (Whisper 보정 대기 중)
const interimTranscript = ref(""); // Web Speech Interim (현재 말하는 중)
const whisperSocket = ref(null);
let audioContext = null;
let audioProcessor = null;
let audioSource = null;
let wsFinalizeResolver = null;

// 다운샘플링 유틸리티 (AudioContext sampleRate -> 16000Hz)
const downsampleBuffer = (buffer, sampleRate, outSampleRate) => {
  if (outSampleRate >= sampleRate) {
    return buffer;
  }
  const sampleRateRatio = sampleRate / outSampleRate;
  const newLength = Math.round(buffer.length / sampleRateRatio);
  const result = new Float32Array(newLength);
  let offsetResult = 0;
  let offsetBuffer = 0;
  while (offsetResult < result.length) {
    const nextOffsetBuffer = Math.round((offsetResult + 1) * sampleRateRatio);
    let accum = 0, count = 0;
    for (let i = offsetBuffer; i < nextOffsetBuffer && i < buffer.length; i++) {
      accum += buffer[i];
      count++;
    }
    result[offsetResult] = accum / count;
    offsetResult++;
    offsetBuffer = nextOffsetBuffer;
  }
  return result;
};

// Update Display Helper
const updateSttDisplay = () => {
  // 공백 처리 등을 섬세하게 조정
  const part1 = whisperTranscript.value.trim();
  const part2 = tempTranscript.value.trim();
  const part3 = interimTranscript.value.trim();

  let combined = part1;
  if (part2) combined += (combined ? " " : "") + part2;
  if (part3) combined += (combined ? " " : "") + part3;

  sttResult.value = combined;
  finalTranscriptAccumulated.value = (part1 + " " + part2).trim() + " ";
};

// ============================================
// Props 정의 (부모 컴포넌트에서 받을 데이터)
// ============================================
const props = defineProps({
  // 연습 세션 정보
  practiceSession: {
    type: Object,
    default: () => ({
      practice_id: null,
      type_id: null,
      topic_id: null,
      set_id: null,
      started_at: null,
    }),
  },
  // 선택 가능한 주제 목록 (Topic 테이블에서)
  availableTopics: {
    type: Array,
    default: () => [],
  },
  // 현재 문제 세트 정보 (question_set 테이블)
  currentQuestionSet: {
    type: Object,
    default: () => ({
      set_id: null,
      level: null,
      question_cnt: null,
      questions: [], // question_bank 테이블의 질문들
    }),
  },
  // 이전에 저장된 답변 (있는 경우)
  savedAnswer: {
    type: Object,
    default: () => null,
  },
});

// ============================================
// Emits 정의 (부모 컴포넌트로 보낼 이벤트)
// ============================================
const emit = defineEmits([
  "topic-changed", // 주제 변경 시
  "answer-submitted", // 답변 제출 시
  "question-changed", // 질문 변경 시
]);

// ============================================
// 1. 주제 관리 (Topic 테이블 기반)
// ============================================
const currentTopic = ref(null); // 선택된 topic_id
const isTopicExpanded = ref(false);
const localTopics = ref([]); // Props or Mock topics

// 주제 선택 핸들러
const selectTopic = async (topicId) => {
  if (currentTopic.value === topicId) {
    isTopicExpanded.value = false;
    return;
  }

  currentTopic.value = topicId;
  emit("topic-changed", topicId);
  isTopicExpanded.value = false;

  // 새로운 주제로 연습 세션 및 문제 다시 로드
  await loadPractice(topicId);
};

// 표시할 주제 목록 (정렬 변경 없음, 12개씩 페이징)
const displayedTopics = computed(() => {
  const source =
    localTopics.value.length > 0 ? localTopics.value : props.availableTopics;

  // Collapse = empty list (logic now handled by CSS max-height/opacity), Expanded = full list
  // Always return source so DOM elements exist for animation
  return source;
});

// 현재 선택된 주제 이름
const currentTopicName = computed(() => {
  if (route.query.type === 'INTRO') return null; // 자기소개 유형은 주제 표시 안함
  const source =
    localTopics.value.length > 0 ? localTopics.value : props.availableTopics;
  const found = source.find(
    (t) => (t.topic_id || t.topicId) === currentTopic.value
  );
  return found ? (found.name || found.topic_name) : (route.query.topicName || "");
});

// 현재 선택된 유형 이름 (한글)
const currentTypeName = computed(() => {
  const typeMap = {
    'INTRO': '자기소개',
    'COMBO': '콤보',
    'ROLEPLAY': '롤플레잉',
    'ADVANCED': '어드밴스'
  };
  const typeKey = route.query.type;
  return typeMap[typeKey] || typeKey;
});

// ============================================
// 2. 질문 관리 (question_bank 테이블 기반)
// ============================================
const currentQuestionIndex = ref(0);

// 로컬 질문 관리 (Props가 없을 경우 대비)
const localQuestions = ref([]);

// 현재 질문 정보
const currentQuestion = computed(() => {
  // 1. Props에 데이터가 있으면 우선 사용
  if (
    props.currentQuestionSet?.questions &&
    props.currentQuestionSet.questions.length > 0
  ) {
    return props.currentQuestionSet.questions[currentQuestionIndex.value];
  }
  // 2. Props가 없으면 로컬에서 불러온 데이터 사용
  if (localQuestions.value.length > 0) {
    return localQuestions.value[currentQuestionIndex.value];
  }
  return null;
});

const showQuestionText = ref(false);
const currentAudio = ref(null); // 현재 재생 중인 오디오 추적

// 오디오 재생 (question_bank의 audio_url)
const playQuestionAudio = () => {
  if (currentQuestion.value && currentQuestion.value.audio_url) {
    // 이전 오디오가 재생 중이면 정지
    if (currentAudio.value) {
      currentAudio.value.pause();
      currentAudio.value.currentTime = 0;
    }

    // 새 오디오 재생
    currentAudio.value = new Audio(currentQuestion.value.audio_url);
    currentAudio.value.play().catch((e) => console.error("오디오 재생 실패:", e));
  }
};

// 질문 번호 표시 (question_bank의 order 필드 사용)
const questionNumber = computed(() => {
  return currentQuestion.value?.order || currentQuestionIndex.value + 1;
});

// ============================================
// 3. 답변 작성 (Practice_answers 테이블로 저장될 데이터)
// ============================================
const koreanScript = ref("");
const maxChars = 1000;
const sttResult = ref("");
const finalTranscriptAccumulated = ref("");
// const pendingWhisper = ref(""); // Removed Hybrid Choice
// const snapshotWebSpeechLen = ref(0); // Removed Hybrid Choice
const isRecording = ref(false);
const recordingTime = ref(0);
let recognition = null;
let timerInterval = null;
let audioRecorder = null;
let audioChunks = [];
const recordedBlob = ref(null);
const recordedDuration = ref(0);
const isAnalyzing = ref(false);

// 오디오 지속 시간 측정 유틸리티
const getDuration = (blob) => {
  return new Promise((resolve) => {
    const audio = new Audio();
    audio.src = URL.createObjectURL(blob);
    audio.addEventListener("loadedmetadata", () => {
      resolve(audio.duration); // 초 단위
    });
  });
};

// 저장된 답변 불러오기
watch(
  () => props.savedAnswer,
  (newAnswer) => {
    if (newAnswer) {
      koreanScript.value = newAnswer.korean_script || "";
      // sttResult.value = newAnswer.english_script || "";
      whisperTranscript.value = newAnswer.english_script || "";
      tempTranscript.value = "";
      interimTranscript.value = "";
      updateSttDisplay();
    }
  },
  { immediate: true },
);

// STT 초기화
const initRecognition = () => {
  if (recognition) return;
  const SpeechRecognition =
    window.SpeechRecognition || window.webkitSpeechRecognition;
  if (!SpeechRecognition) return alert("크롬 브라우저를 사용해 주세요.");

  recognition = new SpeechRecognition();
  recognition.continuous = true;
  recognition.interimResults = true;
  recognition.lang = "en-US";

  recognition.onresult = (event) => {
    let currentInterim = "";
    let newFinal = "";

    for (let i = event.resultIndex; i < event.results.length; ++i) {
      if (event.results[i].isFinal) {
        const text = event.results[i][0].transcript;
        const trimmedText = text.trim();
        const currentWhisper = whisperTranscript.value.trim();
        
        // 중복 방지: Whisper 결과의 끝부분과 일치하면 무시
        if (currentWhisper.endsWith(trimmedText)) {
            console.log(`[Stt] Duplicate ignored: "${trimmedText}"`);
            continue;
        }
        
        newFinal += text + " ";
      } else {
        currentInterim += event.results[i][0].transcript;
      }
    }

    // Web Speech Final 결과를 임시 버퍼에 추가 (Whisper가 오면 대체됨)
    tempTranscript.value += newFinal;
    interimTranscript.value = currentInterim;

    updateSttDisplay();
  };
  recognition.onerror = () => {
    isRecording.value = false;
  };
  recognition.onend = () => {
    if (isRecording.value) recognition.start();
  };
};

// 오디오 녹음 초기화 (MediaRecorder + WebSocket)
const initAudioRecording = async () => {
  try {
    const stream = await navigator.mediaDevices.getUserMedia({ audio: true });

    // 1. WebSocket 연결 (Whisper Server)
    // AI 서버 주소 (환경 변수 사용)
    const wsUrl = import.meta.env.VITE_WHISPER_WS_URL;
    if (!wsUrl) {
      console.error("VITE_WHISPER_WS_URL is not defined in environment variables.");
      alert("AI 서버 설정이 올바르지 않습니다.");
      return;
    }
    whisperSocket.value = new WebSocket(wsUrl);
    whisperSocket.value.onopen = () => {
      console.log("[WS] Whisper Server connected");
    };
    whisperSocket.value.onmessage = (event) => {
      try {
        const data = JSON.parse(event.data);
        if (data.type === 'full' && data.text) {
          console.log("[WS] Whisper Result:", data.text);

          // Auto-Replace Logic:
          // 1. Whisper 결과가 도착하면 즉시 확정 텍스트에 추가
          whisperTranscript.value += data.text + " ";

          // 2. 현재 쌓여있는 Web Speech 임시 버퍼(tempString)를 비움
          //    (Whisper가 해당 구간을 대체했다고 가정)
          //    주의: 사용자가 말을 계속 하고 있다면 tempTranscript에 다음 문장이 일부 들어있을 수 있음.
          //    하지만 VAD(Silence) 기반 트리거이므로, 문장이 끝난 시점일 가능성이 높음.
          //    더 정교하게 하려면 snapshotLen을 쓰지만, 자동 모드에서는 즉시 비우는게 자연스러움.
          tempTranscript.value = "";

          updateSttDisplay();

          if (wsFinalizeResolver) {
            wsFinalizeResolver();
            wsFinalizeResolver = null;
          }
        }
        if (data.type === 'vad_debug') {
          console.debug("[WS][VAD]", data);
        }
      } catch (e) {
        console.error("[WS] Message Parse Error", e);
      }
    };

    // 상세 로그를 위한 onclose 추가
    whisperSocket.value.onclose = (event) => {
      console.log(`[WS] Closed: Code=${event.code}, Reason=${event.reason}, Clean=${event.wasClean}`);
      if (wsFinalizeResolver) {
        wsFinalizeResolver();
        wsFinalizeResolver = null;
      }
      if (event.code === 1006) {
        console.error("[WS] 1006 Error: 비정상 종료. 서버 접근 불가, 방화벽 차단, 또는 SSL 인증서 문제일 가능성이 높습니다.");
      }
    };

    whisperSocket.value.onerror = (e) => {
      console.error("[WS] Error Event:", e);
      // 에러 이벤트 객체 자체에는 세부 정보가 거의 없음. onclose 로그를 확인해야 함.
    };

    // 2. AudioContext로 Raw PCM 추출 및 전송
    audioContext = new (window.AudioContext || window.webkitAudioContext)();
    audioSource = audioContext.createMediaStreamSource(stream);

    // AudioWorklet 추가
    try {
      await audioContext.audioWorklet.addModule('/audio-processor.js');
      const audioWorkletNode = new AudioWorkletNode(audioContext, 'audio-processor');

      audioWorkletNode.port.onmessage = (event) => {
        if (whisperSocket.value && whisperSocket.value.readyState === WebSocket.OPEN) {
          const inputData = event.data;
          // Downsample to 16kHz using existing helper
          const downsampled = downsampleBuffer(inputData, audioContext.sampleRate, 16000);
          whisperSocket.value.send(downsampled);
        }
      };

      audioSource.connect(audioWorkletNode);
      audioWorkletNode.connect(audioContext.destination); // 파이프라인 유지용

      // Cleanup을 위해 레퍼런스 저장 (기존 audioProcessor 변수 재활용 또는 새로운 변수 사용)
      audioProcessor = audioWorkletNode;
    } catch (err) {
      console.error("AudioWorklet 로드 실패:", err);
      // Fallback or Alert
    }

    // 3. MediaRecorder (파일 저장용)
    const mimeType = MediaRecorder.isTypeSupported("audio/webm;codecs=opus")
      ? "audio/webm;codecs=opus"
      : "audio/webm";

    audioRecorder = new MediaRecorder(stream, { mimeType });
    audioChunks = [];

    audioRecorder.ondataavailable = (event) => {
      if (event.data.size > 0) {
        audioChunks.push(event.data);
      }
    };

    audioRecorder.onstop = async () => {
      const blob = new Blob(audioChunks, { type: mimeType });
      recordedBlob.value = blob;
      const duration = await getDuration(blob);
      recordedDuration.value = Math.round(duration);
      console.log("녹음 완료:", { size: blob.size, duration: recordedDuration.value, type: blob.type });

      // Cleanup WebSocket & AudioContext
      if (whisperSocket.value) {
          if (whisperSocket.value.readyState === WebSocket.OPEN) {
            whisperSocket.value.send(JSON.stringify({ type: "end_of_stream" }));
            await new Promise((resolve) => {
              wsFinalizeResolver = resolve;
              setTimeout(resolve, 2500);
            });
          }
          if (whisperSocket.value.readyState === WebSocket.OPEN || whisperSocket.value.readyState === WebSocket.CONNECTING) {
            whisperSocket.value.close();
          }
          whisperSocket.value = null;
      }
      if (audioProcessor) {
        audioProcessor.disconnect();
        audioSource.disconnect();
        audioProcessor = null;
        audioSource = null;
      }
      if (audioContext) {
        audioContext.close();
        audioContext = null;
      }
    };

    audioRecorder.start();
  } catch (e) {
    console.error("오디오 녹음 초기화 실패:", e);
    alert("마이크 접근 권한이 필요합니다.");
  }
};

// 녹음 토글
const toggleRecording = async () => {
  if (isRecording.value) {
    if (recognition) recognition.stop();
    if (audioRecorder && audioRecorder.state === "recording") {
      audioRecorder.stop();
    }
    clearInterval(timerInterval);
    isRecording.value = false;
  } else {
    initRecognition();
    await initAudioRecording();

    recordedBlob.value = null;
    recordedDuration.value = 0;
    sttResult.value = "";
    recordingTime.value = 0;
    finalTranscriptAccumulated.value = "";

    // STT 관련 변수 초기화 (중요: 이전 기록 삭제)
    whisperTranscript.value = "";
    tempTranscript.value = "";
    interimTranscript.value = "";

    try {
      recognition.start();
      isRecording.value = true;
      timerInterval = setInterval(() => {
        recordingTime.value++;
        if (recordingTime.value >= 180) toggleRecording();
      }, 1000);
    } catch (e) {
      console.error(e);
    }
  }
};

// ============================================
// 4. AI 분석 및 피드백 (Refactored)
// ============================================
const isAnalyzed = ref(false);
const currentTab = ref("sentence");
const selectedSentenceIndex = ref(null);
const currentPage = ref(0);
const itemsPerPage = 2;

// 피드백 데이터 (API 응답으로 채워질 예정)
const feedbackData = ref([]);
const overallFeedback = ref([]);
const aiImprovedAnswer = ref("");
const feedbackError = ref(null);

const pollForFeedback = (practiceAnswerId) => {
  pollInterval = setInterval(async () => {
    try {
      const res = await practicesApi.getPracticeFeedback(practiceAnswerId);
      const result = res.data;

      if (result.feedbackStatus === "COMPLETED") {
        clearInterval(pollInterval);
        isAnalyzing.value = false;

        // 문장 피드백 매핑
        feedbackData.value = (result.scriptCorrections || []).map((item) => ({
          original: item.originalSegment,
          improved: item.correctedSegment,
          reason: item.comment || "피드백이 없습니다.",
        }));

        // 종합 피드백 매핑
        overallFeedback.value = [
          {
            label: "주제 적합성",
            text: result.relevanceFeedback || "피드백 없음"
          },
          {
            label: "논리성",
            text: result.logicFeedback || "피드백 없음"
          },
          {
            label: "유창성",
            text: result.fluencyFeedback || "피드백 없음"
          },
        ];
        aiImprovedAnswer.value = result.aiImprovedAnswer || "";

        isAnalyzed.value = true;
        currentPage.value = 0;
        emit("answer-submitted", result);
      } else if (result.feedbackStatus === "FAILED") {
        clearInterval(pollInterval);
        isAnalyzing.value = false;
        feedbackError.value = "피드백 생성에 실패했습니다. 다시 시도해주세요.";
      }
      // PROCESSING 중에는 아무것도 하지 않고 다음 폴링을 기다림
    } catch (error) {
      clearInterval(pollInterval);
      isAnalyzing.value = false;
      console.error("피드백 조회 실패:", error);
      feedbackError.value = "피드백을 가져오는 중 오류가 발생했습니다.";
    }
  }, 3000); // 3초마다 폴링
};

// ============================================
// Whisper 결과 수락/거절 (Hybrid Choice) - REMOVED for Auto Mode
// ============================================
/*
const acceptWhisper = () => { ... }
const rejectWhisper = () => { ... }
*/

const analyze = async () => {
  if (!currentQuestion.value || !recordedBlob.value) {
    return alert("먼저 답변을 녹음해주세요.");
  }
  if (!practiceIdRef.value) {
    return alert("연습 세션 ID가 유효하지 않습니다.");
  }

  try {
    isAnalyzing.value = true;
    isAnalyzed.value = false;
    feedbackError.value = null;

    const audioFile = new File([recordedBlob.value], "recording.mp3", {
      type: "audio/mpeg",
    });

    const requestData = {
      questionId: currentQuestion.value.question_id,
      koreanScript: koreanScript.value,
      englishScript: sttResult.value,
    };

    const payload = {
      request: requestData,
      audio: audioFile,
    };

    const response = await practicesApi.savePracticeSession(
      practiceIdRef.value,
      payload
    );

    const practiceAnswerId = response.data.practiceAnswerId;
    if (practiceAnswerId) {
      pollForFeedback(practiceAnswerId);
    } else {
      throw new Error("practiceAnswerId를 받지 못했습니다.");
    }
  } catch (error) {
    isAnalyzing.value = false;
    console.error("분석 요청 실패:", error);
    feedbackError.value = "분석 요청에 실패했습니다. 다시 시도해주세요.";
  }
};


// 페이지네이션
const totalPages = computed(() =>
  Math.ceil(feedbackData.value.length / itemsPerPage),
);
const paginatedFeedback = computed(() => {
  const start = currentPage.value * itemsPerPage;
  const end = start + itemsPerPage;
  return feedbackData.value.slice(start, end);
});

const goToNextPage = () => {
  if (currentPage.value < totalPages.value - 1) {
    currentPage.value++;
    selectedSentenceIndex.value = null;
  }
};

const goToPrevPage = () => {
  if (currentPage.value > 0) {
    currentPage.value--;
    selectedSentenceIndex.value = null;
  }
};

const highlightFromCard = (index) => {
  const absoluteIndex = currentPage.value * itemsPerPage + index;
  selectedSentenceIndex.value = selectedSentenceIndex.value === absoluteIndex ? null : absoluteIndex;
};

// ============================================
// 5. 다음 문제 / 다시 하기 액션
// ============================================

const resetState = (keepKoreanScript = false) => {
  // 입력 및 녹음 데이터 초기화
  if (!keepKoreanScript) {
    koreanScript.value = "";
  }
  sttResult.value = "";
  recordedBlob.value = null;
  recordedDuration.value = 0;
  recordingTime.value = 0;
  finalTranscriptAccumulated.value = "";

  // Custom States 초기화
  whisperTranscript.value = "";
  tempTranscript.value = "";
  interimTranscript.value = "";

  // 피드백 관련 데이터 초기화
  isAnalyzed.value = false;
  isAnalyzing.value = false;
  feedbackData.value = [];
  overallFeedback.value = [];
  aiImprovedAnswer.value = "";
  feedbackError.value = null;
  currentTab.value = "sentence";
  selectedSentenceIndex.value = null;
  currentPage.value = 0;

  // 질문 텍스트 접기 (다음 문제로 넘어갈 때 기본값으로)
  showQuestionText.value = false;

  // 인터벌/녹음기 정리
  if (timerInterval) clearInterval(timerInterval);
  if (pollInterval) clearInterval(pollInterval);
  isRecording.value = false;

  // 오디오 정리
  if (currentAudio.value) {
    currentAudio.value.pause();
    currentAudio.value = null;
  }

  if (whisperSocket.value) {
    whisperSocket.value.close();
    whisperSocket.value = null;
  }
  if (audioContext) {
     audioContext.close().catch(()=>{});
     audioContext = null;
  }
};

const retryQuestion = () => {
  if (confirm("현재 문제를 다시 연습해보시겠습니까?")) {
    resetState(true); // true를 전달하여 한국어 스크립트 유지
    // 스크롤을 맨 위로 (질문 다시 볼 수 있게)
    window.scrollTo({ top: 0, behavior: 'smooth' });
  }
};

const isLastQuestion = computed(() => {
  const total = localQuestions.value.length;
  // 디버깅용 로그: 현재 인덱스와 전체 문제 수 확인
  console.log(`[PracticeQuestionView] isLastCheck: current=${currentQuestionIndex.value}, total=${total}`);
  if (total === 0) return true;
  return currentQuestionIndex.value >= total - 1;
});

const nextQuestion = () => {
  console.log("다음 문제로 이동합니다.");
  resetState();
  currentQuestionIndex.value++;
  // 스크롤 맨 위로
  window.scrollTo({ top: 0, behavior: 'smooth' });
};

const completePractice = () => {
  console.log("연습을 종료하고 목록으로 돌아갑니다.");
  router.push('/practice');
};

// ============================================
// 6. 초기화 및 정리 (Refactored)
// ============================================

// Helper function to determine typeId based on type and level
const getDynamicTypeId = (type, level) => {
  switch (type) {
    case "INTRO":
      return 1;
    case "COMBO":
      if (level >= 1 && level <= 2) return 2;
      if (level >= 3 && level <= 6) return 3;
      break;
    case "ROLEPLAY":
      if (level >= 1 && level <= 2) return Math.random() < 0.5 ? 4 : 5; // 4, 5 중 랜덤
      if (level >= 3 && level <= 4) return Math.random() < 0.5 ? 5 : 6; // 5, 6 중 랜덤
      if (level >= 5 && level <= 6) return 6;
      break;
    case "ADVANCED":
      return 7;
    default:
      return null; // or a default typeId
  }
  return null; // Should not be reached if logic is correct
};

const loadPractice = async (topicId) => {
  resetState();
  currentQuestionIndex.value = 0;
  localQuestions.value = [];

  const queryType = route.query.type;
  const surveyId = Number(route.query.surveyId);
  let surveyLevel = null;

  if (surveyId) {
    try {
      const response = await surveysApi.getSurveyById(surveyId);
      surveyLevel = response.data.level;
    } catch (error) {
      console.error("설문 정보 로드 실패:", error);
    }
  }

  try {
    const dynamicTypeId = getDynamicTypeId(queryType, surveyLevel);
    if (!dynamicTypeId) {
      throw new Error(`Invalid type or level. Could not determine typeId for type: ${queryType}, level: ${surveyLevel}`);
    }

    const startRes = await practicesApi.startPractice({
      surveyId,
      topicId: topicId,
      typeId: dynamicTypeId,
    });
    practiceIdRef.value = startRes.data.practiceId;

    const problemRes = await practicesApi.getPracticeProblem(practiceIdRef.value);

    if (problemRes.data && problemRes.data.questions) {
      localQuestions.value = problemRes.data.questions.map((q) => ({
        question_id: q.questionId,
        order: q.questionOrder,
        question_text: q.questionText,
        audio_url: q.audioUrl,
      }));
      console.log(`[PracticeQuestionView] 새로운 주제의 문제 로드 완료: 총 ${localQuestions.value.length}개`);
    }
  } catch (error) {
    console.error("연습 문제 로드 실패:", error);
    localQuestions.value = [{
      question_id: 999,
      order: 1,
      question_text: "문제를 불러오는데 실패했습니다. 페이지를 새로고침 해주세요.",
      audio_url: "",
    }];
  }
};


onMounted(async () => {
  // 1. 라우터 쿼리 파라미터 확인
  let queryTopicId = Number(route.query.topic);
  const queryType = route.query.type; // This is a string like "COMBO"
  let surveyId = Number(route.query.surveyId);
  let surveyLevel = null;

  // [INTRO 예외 처리] 설문 ID가 없고 INTRO 타입이면, 최근 설문을 자동으로 가져옴
  if (queryType === 'INTRO' && !surveyId) {
    try {
      const res = await surveysApi.getSurveyList();
      const list = res.data?.surveySummaryResponses || (Array.isArray(res.data) ? res.data : []);
      if (list.length > 0) {
        // 가장 최근 설문 사용
        surveyId = list[0].surveyId;
        console.log(`[PracticeQuestionView] INTRO 모드: 최근 설문(ID:${surveyId})을 사용합니다.`);
      } else {
        alert("자기소개 연습을 위해서는 최소 1개의 설문 데이터가 필요합니다. 설문을 먼저 진행해주세요.");
        router.push('/survey');
        return;
      }
      // 가상의 토픽 ID 할당
      if (!queryTopicId) queryTopicId = 101;
    } catch (e) {
      console.error("설문 목록 자동 조회 실패:", e);
      alert("설문 정보를 불러올 수 없어 연습을 시작할 수 없습니다.");
      router.push('/practice');
      return;
    }
  }

  // 2. 주제 데이터 로드 (surveyId가 있으면 해당 설문 토픽 우선)
  if (surveyId) {
    try {
      const response = await surveysApi.getSurveyById(surveyId);
      surveyLevel = response.data.level;
      if (response.data && response.data.selectedTopics) {
        localTopics.value = response.data.selectedTopics.map((t) => ({
          topic_id: t.topicId,
          topic_name: t.topicName,
        }));
      }
    } catch (error) {
      console.error("설문 토픽 로드 실패:", error);
    }
  }

  // 데이터가 여전히 없으면 MOCK 데이터 로드 (테스트용)
  if (localTopics.value.length === 0 && props.availableTopics.length === 0) {
    localTopics.value = [
      { topic_id: 101, topic_name: "영화보기" },
      { topic_id: 102, topic_name: "공원 가기" },
    ];
  }

  // 3. 초기 주제 선택 및 문제 로드
  const initialTopicId = queryTopicId || props.practiceSession.topic_id || localTopics.value[0]?.topic_id;
  if (initialTopicId) {
    currentTopic.value = Number(initialTopicId);
    await loadPractice(currentTopic.value);
  }
});

onBeforeUnmount(() => {
  if (timerInterval) clearInterval(timerInterval);
  if (pollInterval) clearInterval(pollInterval);
  if (recognition) recognition.stop();
  if (audioRecorder && audioRecorder.state === "recording") {
    audioRecorder.stop();
  }

  // 페이지 이동 시 오디오 즉시 중지
  if (currentAudio.value) {
    currentAudio.value.pause();
    currentAudio.value = null; // 참조 해제
  }
});
</script>

<template>
  <div class="page-container">
    <nav class="topic-section" v-if="route.query.type !== 'INTRO'">
      <button class="expand-btn" @click="isTopicExpanded = !isTopicExpanded">
        {{ isTopicExpanded ? "접기 ▲" : "주제 더보기 ▼" }}
      </button>

      <div class="topic-grid" :class="{ expanded: isTopicExpanded }">
        <button
          v-for="topic in displayedTopics"
          :key="topic.topic_id"
          :class="['tab-btn', { active: currentTopic === topic.topic_id }]"
          @click="selectTopic(topic.topic_id)"
        >
          {{ topic.name || topic.topic_name }}
        </button>
      </div>
    </nav>

    <main class="page-content">
      <div class="main-grid">
      <section class="input-area">
        <!-- 질문 표시 (question_bank 테이블 기반) -->
        <div class="question-container" v-if="currentQuestion">
          <!-- 유형 배지 (상단 배치) -->
          <!-- 유형 배지 + 토픽 배지 (상단 배치) -->
          <div class="type-badge-row">
            <span v-if="currentTypeName" class="current-type-badge">{{ currentTypeName }}</span>
            <span v-if="currentTopicName && route.query.type !== 'INTRO'" class="current-topic-badge">{{ currentTopicName }}</span>
          </div>
          <div class="question-header">
            <div class="q-id-group">
              <h2 class="q-number">Q{{ questionNumber }}</h2>
              <button class="audio-btn" @click="playQuestionAudio">
                <span class="material-icons">volume_up</span>
                <span class="audio-label">질문 듣기</span>
              </button>
            </div>
            <button
              class="toggle-q-btn"
              @click="showQuestionText = !showQuestionText"
            >
              {{ showQuestionText ? "질문 숨기기" : "질문 텍스트 보기" }}
            </button>
          </div>
          <div v-if="showQuestionText" class="question-text-card">
            {{ currentQuestion.question_text }}
          </div>
        </div>

        <!-- 한글 스크립트 입력 -->
        <div class="card">
          <div class="label-row">
            <label class="input-label">한국어 스크립트를 작성해보세요</label>
            <span class="count"
              >{{ koreanScript.length }} / {{ maxChars }}</span
            >
          </div>
          <textarea
            v-model="koreanScript"
            :maxlength="maxChars"
            placeholder="바로 영어로 답하는 게 어려우시다면, 한국어로 먼저 자유롭게 답변을 적어보세요."
          >
          </textarea>
        </div>

        <!-- 영어 답변 녹음 -->
        <div class="card">
          <div class="label-row">
            <label class="input-label">영어로 대답해보세요</label>
            <div class="mic-group">
              <span v-if="isRecording" class="timer">
                {{ Math.floor(recordingTime / 60) }}:{{
                  (recordingTime % 60).toString().padStart(2, "0")
                }}
              </span>
              <button
                @click="toggleRecording"
                :class="['mic-btn', { recording: isRecording }]"
              >
                <span class="material-icons">{{
                  isRecording ? "stop" : "mic"
                }}</span>
              </button>
            </div>
          </div>
          <div class="stt-box" :class="{ 'recording-border': isRecording }">
            <p v-if="sttResult">{{ sttResult }}</p>
            <p v-else class="placeholder">말씀하시면 실시간으로 변환됩니다</p>
          </div>
        </div>

        <!-- AI 분석 버튼 -->
        <div class="analyze-btn-wrapper">
          <div v-if="recordedDuration > 0 && !isRecording" class="recording-status">
            <span>녹음 완료 ({{ Math.floor(recordedDuration / 60) }}:{{ (recordedDuration % 60).toString().padStart(2, '0') }})</span>
          </div>
          <button
            class="analyze-btn"
            @click="analyze"
            :disabled="isAnalyzing || !recordedBlob || isRecording"
          >
            {{ isAnalyzing ? '분석 중...' : 'AI 분석하기' }}
          </button>
        </div>
        <div v-if="feedbackError" class="error-box">
          {{ feedbackError }}
        </div>
      </section>

      <!-- 피드백 결과 (Type_feedbacks 테이블 기반) -->
      <section class="analysis-area" v-if="isAnalyzed">
        <div class="bookmark-tabs">
          <button
            :class="['bookmark', { active: currentTab === 'sentence' }]"
            @click="currentTab = 'sentence'"
          >
            문장 피드백
          </button>
          <button
            :class="['bookmark', { active: currentTab === 'overall' }]"
            @click="currentTab = 'overall'"
          >
            종합 피드백
          </button>
        </div>

        <div class="feedback-card">
          <h3 class="result-title">오꿀쌤 피드백</h3>



          <div v-if="currentTab === 'sentence'">
            <!-- 문장 피드백 탭: 추천 답변 자리에 개선 문장 리스트가 들어간 말풍선 배치 -->
            <div class="okkul-feedback-container">
              <div class="okkul-character">
                <img :src="okkulSvg" alt="오꿀쌤" class="okkul-img" />
                <span class="okkul-name">오꿀쌤</span>
              </div>
              <div class="speech-bubble">
                <h4 class="bubble-title">개선 문장</h4>
                <div class="report-box-inner">
                  <span
                    v-for="(item, idx) in feedbackData"
                    :key="idx"
                    :class="[
                      'report-span',
                      { highlighted: selectedSentenceIndex === idx },
                    ]"
                    @click="selectedSentenceIndex = selectedSentenceIndex === idx ? null : idx"
                  >
                    {{ item.improved }}
                  </span>
                </div>
              </div>
            </div>

            <div class="detail-list">
              <div
                v-for="(item, idx) in paginatedFeedback"
                :key="idx"
                class="detail-item"
                @click="highlightFromCard(idx)"
                :class="{
                  'selected-card':
                    selectedSentenceIndex === currentPage * itemsPerPage + idx,
                }"
              >
                <div class="sentence-row">
                  <span class="badge orig">기존</span> {{ item.original }}
                </div>
                <div class="sentence-row">
                  <span class="badge impr">개선</span> {{ item.improved }}
                </div>
                <div class="reason-text">
                  <span class="material-icons reason-icon">lightbulb</span>
                  {{ item.reason }}
                </div>
              </div>
            </div>

            <!-- 페이지네이션 -->
            <div class="pagination" v-if="totalPages > 1">
              <button
                class="page-btn"
                @click="goToPrevPage"
                :disabled="currentPage === 0"
              >
                <span class="material-icons">chevron_left</span>
              </button>
              <span class="page-info"
                >{{ currentPage + 1 }} / {{ totalPages }}</span
              >
              <button
                class="page-btn"
                @click="goToNextPage"
                :disabled="currentPage === totalPages - 1"
              >
                <span class="material-icons">chevron_right</span>
              </button>
            </div>
          </div>

          <div v-if="currentTab === 'overall'" class="overall-section">
            <!-- 오꿀쌤 추천 답변을 종합 피드백 탭으로 이동 -->
            <div class="okkul-feedback-container">
              <div class="okkul-character">
                <img :src="okkulSvg" alt="오꿀쌤" class="okkul-img" />
                <span class="okkul-name">오꿀쌤</span>
              </div>
              <div class="speech-bubble" v-if="aiImprovedAnswer">
                <h4 class="bubble-title">추천 답변</h4>
                <p class="bubble-text">{{ aiImprovedAnswer }}</p>
              </div>
              <div class="speech-bubble" v-else>
                <h4 class="bubble-title">분석 중...</h4>
                <p class="bubble-text">잠시만 기다려주세요, 답변을 분석하고 있습니다!</p>
              </div>
            </div>

            <div
              v-for="(feedback, index) in overallFeedback"
              :key="index"
              class="overall-item"
            >
              <h4 class="overall-label">{{ feedback.label }}</h4>
              <p class="overall-text">{{ feedback.text }}</p>
            </div>


          </div>
        </div>

        <!-- 하단 액션 버튼 그룹 -->
        <div class="feedback-actions">
          <button class="action-btn secondary" @click="retryQuestion">
            <span class="material-icons">refresh</span>
            다시 답변하기
          </button>

          <button v-if="!isLastQuestion" class="action-btn primary" @click="nextQuestion">
            다음 문제로 이동
            <span class="material-icons">arrow_forward</span>
          </button>

          <button v-else class="action-btn primary" @click="completePractice">
            연습 종료하기
            <span class="material-icons">check</span>
          </button>
        </div>
      </section>
      </div>
    </main>
  </div>
</template>

<style scoped>
.page-container {
  min-height: 100vh;
  background: #FDFBF5; /* Soft beige background fixed for light theme */
  /* Override global styles */
  padding: 24px !important;
  display: block !important;
}

.page-content {
  max-width: 1400px;
  margin: 0 auto;
  padding: 0;
}

@media (max-width: 1024px) {
  .page-content {
    padding: 24px 32px;
  }
}

@media (max-width: 768px) {
  .page-content {
    padding: 16px 24px;
  }
}

/* 질문 영역 스타일 */
.input-area {
  display: flex;
  flex-direction: column;
  gap: 20px;
}
.question-container {
  margin-bottom: 20px;
}
.question-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 10px;
}
.q-id-group {
  display: flex;
  align-items: center;
  gap: 12px;
  padding-left: 12px; /* 왼쪽 여백 추가 */
}
.q-number {
  font-size: 32px;
  font-weight: 800;
  margin: 0;
}

.type-badge-row {
  margin-bottom: 12px; /* 헤더와의 간격 조정 */
  display: flex;
  justify-content: flex-start;
  gap: 8px; /* 배지 간 간격 */
}

/* 배지 공통 스타일 적용을 위해 각각 정의하되 속성 통일 */
.current-topic-badge {
  background-color: var(--primary-color);
  color: #212529;
  width: auto;
  min-width: 120px;
  height: 36px;
  padding: 0 20px;
  border-radius: 18px;
  font-weight: 700;
  font-size: 0.95rem;
  box-shadow: var(--shadow-sm);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  white-space: nowrap;
  flex-shrink: 0; /* 압축 방지 */
}

.current-type-badge {
  background-color: #99C13A;
  color: #FFFFFF;
  width: auto;
  min-width: 120px;
  height: 36px;
  padding: 0 20px;
  border-radius: 18px;
  font-weight: 700;
  font-size: 0.95rem;
  box-shadow: var(--shadow-sm);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  white-space: nowrap;
  flex-shrink: 0; /* 압축 방지 */
}

.audio-btn {
  width: auto;
  min-width: 44px;
  height: 44px;
  padding: 0 16px;
  border-radius: 22px;
  border: none;
  background: var(--primary-color);
  color: #212529;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  box-shadow: var(--shadow-sm);
  transition: all 0.2s;
  animation: pulse-audio 2s infinite;
}

@keyframes pulse-audio {
  0% { box-shadow: 0 0 0 0 rgba(255, 215, 0, 0.6); }
  70% { box-shadow: 0 0 0 10px rgba(255, 215, 0, 0); }
  100% { box-shadow: 0 0 0 0 rgba(255, 215, 0, 0); }
}

.audio-label {
  font-weight: 700;
  font-size: 1rem;
}
.audio-btn:hover {
  background: var(--primary-hover);
  transform: scale(1.05);
  box-shadow: var(--shadow-md);
}
.audio-btn:active {
  transform: scale(0.95);
}

.toggle-q-btn {
  background: none;
  border: none;
  color: var(--text-tertiary);
  font-size: 0.875rem;
  font-weight: 600;
  cursor: pointer;
  text-decoration: underline;
  transition: color 0.2s;
}
.toggle-q-btn:hover {
  color: var(--primary-color);
}

.question-text-card {
  background: var(--bg-secondary);
  border: var(--border-primary);
  border-radius: 16px;
  padding: 24px;
  margin-bottom: 24px;
  box-shadow: var(--shadow-md);
  font-size: 1rem;
  font-weight: 700;
  line-height: 1.6;
  color: var(--text-primary);
}

/* 1. 주제 선택 */
.topic-section {
  margin-bottom: 32px; /* 간격 추가 */
  width: 100%;
}
.topic-grid {
  display: grid;
  /* 한 줄에 6개씩 배치 */
  grid-template-columns: repeat(6, 1fr);
  gap: 12px;
  /* Animation - Collapsed State */
  max-height: 0;
  opacity: 0;
  padding: 0 4px; /* Horizontal padding kept, vertical 0 */
  margin-bottom: 0px;
  margin-top: 0px;

  overflow: hidden;
  transition: all 0.3s cubic-bezier(0.4, 0, 0.2, 1);
}

/* 태블릿 환경: 4열 */
@media (max-width: 1200px) {
  .topic-grid {
    grid-template-columns: repeat(4, 1fr);
  }
}

/* 모바일 환경: 2열 */
@media (max-width: 768px) {
  .topic-grid {
    grid-template-columns: repeat(2, 1fr);
    gap: 8px;
  }
}


.topic-grid.expanded {
  max-height: 2000px;
  opacity: 1;
  padding: 4px;
  margin-top: 12px; /* Add margin when expanded */
}

.tab-btn {
  width: 100%;
  height: 44px;
  padding: 0 16px;
  border-radius: 12px;
  border: 1px solid var(--border-color);
  background: #FFFFFF; /* 선택 안됐을 때 흰색 배경 */
  cursor: pointer;
  font-size: clamp(0.7rem, 0.9vw + 0.4rem, 0.875rem);
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: all 0.2s;
  color: var(--text-secondary);
  box-shadow: var(--shadow-sm);
}

.tab-btn:hover:not(.active) {
  border-color: var(--primary-color);
  background: var(--bg-tertiary);
}

.tab-btn.active {
  background: var(--primary-color);
  color: #212529;
  border-color: var(--primary-color);
  box-shadow: var(--shadow-md);
  transform: translateY(-2px);
}

.expand-btn {
  display: block;
  margin: 12px auto 0;
  background: var(--bg-tertiary);
  border: none;
  border-radius: 20px;
  padding: 8px 20px;
  font-weight: 700;
  font-size: 0.875rem;
  cursor: pointer;
  color: var(--text-secondary);
  transition: all 0.2s;
}
.expand-btn:hover {
  background: var(--primary-light);
  color: #8B7300;
}

/* 2. 레이아웃 및 카드 */
.main-grid {
  display: flex;
  flex-direction: column;
  gap: 30px;
}
.card {
  background: #FFFFFF;
  border-radius: 20px;
  padding: 32px;
  border: var(--border-primary);
  box-shadow: var(--shadow-sm);
}
.label-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 12px;
}
.input-label {
  font-weight: 700;
  font-size: 1rem;
  color: var(--text-primary);
}
.count {
  font-size: 0.8125rem;
  color: var(--text-tertiary);
}

textarea {
  width: 100%;
  min-height: 140px;
  border: var(--border-primary);
  border-radius: 12px;
  padding: 10px;
  font-family: inherit;
  font-size: 1rem;
  font-weight: 500;
  background: var(--bg-tertiary);
  color: var(--text-primary);
  resize: vertical;
  transition: all 0.2s;
}

textarea:focus {
  outline: none;
  background: var(--bg-secondary);
  border-color: var(--primary-color);
  box-shadow: 0 0 0 4px var(--primary-light);
}

/* Whisper 제안 스타일 - REMOVED */

textarea::placeholder {
  color: var(--text-tertiary);
  font-style: italic;
  font-weight: 400;
}

/* 3. STT 박스 */
.stt-box {
  min-height: 100px;
  background: var(--bg-tertiary);
  border: 2px dashed var(--primary-light);
  border-radius: 12px;
  padding: 10px;
  font-size: 1rem;
  color: var(--text-primary);
  transition: all 0.2s;
}

.placeholder {
  color: var(--text-tertiary);
  font-style: italic;
}

.recording-border {
  border-style: solid;
  border-color: #ef4444;
  background: rgba(239, 68, 68, 0.05);
}

.mic-btn {
  width: 52px;
  height: 52px;
  border-radius: 50%;
  border: none;
  background: var(--primary-color);
  color: #212529;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: all 0.3s cubic-bezier(0.4, 0, 0.2, 1);
  box-shadow: var(--shadow-md);
}

.mic-btn:hover:not(.recording) {
  background: var(--primary-hover);
  transform: translateY(-2px);
  box-shadow: var(--shadow-lg);
}

.mic-group {
  display: flex;
  align-items: center;
  gap: 12px;
}

.timer {
  color: #ef4444;
  font-weight: 700;
  font-family: 'JetBrains Mono', monospace;
  font-size: 1.1rem;
}

@keyframes pulse {
  0% { box-shadow: 0 0 0 0 rgba(239, 68, 68, 0.4); }
  70% { box-shadow: 0 0 0 15px rgba(239, 68, 68, 0); }
  100% { box-shadow: 0 0 0 0 rgba(239, 68, 68, 0); }
}

.mic-btn.recording {
  background: #ef4444;
  color: white;
  animation: pulse 1.5s infinite;
  transform: scale(1.1);
}

/* 5. 분석 결과 섹션 */
.feedback-actions {
  display: flex;
  justify-content: center;
  gap: 16px;
  margin-top: 40px;
  padding-bottom: 40px;
}

.action-btn {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 14px 28px;
  border-radius: 16px;
  font-weight: 700;
  font-size: 1.1rem;
  cursor: pointer;
  transition: all 0.2s;
  border: none;
}

.action-btn .material-icons {
  font-size: 1.4rem;
}

.action-btn.secondary {
  background: #FFEBEE;
  border: 2px solid #FFCDD2;
  color: #D32F2F;
}

.action-btn.secondary:hover {
  background: #FFCDD2;
  border-color: #EF9A9A;
  color: #B71C1C;
}

.action-btn.primary {
  background: var(--primary-color);
  color: #212529;
  box-shadow: var(--shadow-md);
}

.action-btn.primary:hover {
  background: var(--primary-hover);
  transform: translateY(-2px);
  box-shadow: var(--shadow-lg);
}

.bookmark-tabs {
  display: flex;
  gap: 8px;
  margin-bottom: -1px;
}
.bookmark {
  padding: 12px 24px;
  background: var(--bg-tertiary);
  border: var(--border-primary);
  border-bottom: none;
  border-radius: 12px 12px 0 0;
  font-weight: 700;
  cursor: pointer;
  transition: all 0.2s;
  color: var(--text-tertiary);
}

.bookmark:hover:not(.active) {
  background: var(--bg-secondary);
  color: var(--text-secondary);
}

.bookmark.active {
  background: var(--primary-color);
  color: #212529;
  border-bottom: 2px solid var(--primary-color);
  transform: translateY(-2px);
}

.feedback-card {
  background: var(--bg-secondary);
  border: var(--border-primary);
  border-radius: 0 20px 20px 20px;
  padding: 32px;
  box-shadow: var(--shadow-lg);
  position: relative;
}

.result-title {
  font-size: 1.4rem;
  font-weight: 800;
  color: var(--text-primary);
  display: inline-block;
  padding-bottom: 4px;
  margin-bottom: 20px;
  position: relative;
}

.result-title::after {
  content: '';
  position: absolute;
  bottom: 0;
  left: 0;
  width: 100%;
  height: 4px;
  background: var(--primary-color);
  border-radius: 2px;
}

.report-box {
  background: var(--bg-tertiary);
  padding: 24px;
  border-radius: 16px;
  border: var(--border-thin);
  line-height: 1.8;
  margin-bottom: 24px;
  font-size: 1.05rem;
  color: var(--text-primary);
}

.badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 4px 12px;
  border-radius: 10px;
  font-weight: 800;
  font-size: 0.75rem;
  letter-spacing: -0.01em;
  border: 1.5px solid transparent;
  box-shadow: 0 2px 4px rgba(0,0,0,0.05);
  text-transform: none; /* 한글이므로 필요 없음 */
}

.badge.orig {
  background: #FFF5F5;
  color: #E03131;
  border: 1px solid #FFA8A8;
  border-radius: 8px;
}

.badge.impr {
  background: #EBFBEE;
  color: #2F9E44;
  border: 1px solid #96F2A7;
  border-radius: 8px;
}

.report-span {
  transition: all 0.2s;
  padding: 2px 0;
  cursor: pointer;
}

.report-span:hover {
  background: var(--primary-light);
}

.report-span.highlighted {
  background: var(--primary-color);
  color: #212529;
  padding: 2px 4px;
  border-radius: 4px;
  font-weight: 700;
}

.detail-list {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

/* Sentence Feedback Card */
.detail-item {
  padding: 28px; /* Matched with overall-item */
  background: #FFFFFF;
  border: 1px solid #F5EAD8; /* Matched with overall-item */
  border-radius: 20px; /* Matched with overall-item */
  cursor: pointer;
  transition: all 0.3s var(--ease-smooth);
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.03); /* Matched with overall-item */
}

.detail-item:hover {
  border-color: var(--honey-300); /* Matched with overall-item */
  box-shadow: 0 10px 25px rgba(0, 0, 0, 0.06); /* Matched with overall-item */
}

/* indent for aligning with speech bubble */
.detail-item {
  margin-left: 96px; /* 80px (character) + 16px (gap) to align with speech bubble text start */
  border: 2px solid var(--border-color); /* 말풍선과 비슷한 느낌을 위해 테두리 조정 */
  border-radius: 16px;
}

@media (max-width: 768px) {
  .detail-item {
    margin-left: 0;
  }
}

.report-box-inner {
  line-height: 1.8;
  font-size: 1.05rem;
  color: var(--text-primary);
}

.reason-icon {
  font-size: 1.1rem;
  color: var(--primary-color);
  vertical-align: middle;
  margin-right: 4px;
}

.sentence-row {
  margin-bottom: 8px;
  font-size: 0.95rem;
  line-height: 1.5;
}

.reason-text {
  font-size: 0.875rem;
  color: var(--text-tertiary);
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px dotted var(--border-primary);
}

.detail-item.selected-card {
  border-color: var(--primary-color);
  background: var(--bg-secondary);
  box-shadow: var(--shadow-md);
  transform: translateX(8px);
}

.overall-section {
  display: flex;
  flex-direction: column;
  gap: 24px;
}

.overall-item {
  background: #FFFFFF;
  padding: 28px;
  border-radius: 20px;
  border: 1px solid #F5EAD8;
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.03);
  transition: all 0.3s var(--ease-smooth);
}

.overall-item:hover {
  box-shadow: 0 10px 25px rgba(0, 0, 0, 0.06);
  border-color: var(--honey-300);
}

.overall-label {
  display: inline-flex;
  padding: 6px 14px;
  background: var(--honey-100);
  color: #8B7300;
  border: 1px solid var(--honey-200);
  border-radius: 12px;
  font-size: 0.85rem;
  font-weight: 800;
  margin: 0 0 16px 0;
  letter-spacing: -0.01em;
}

.overall-text {
  font-size: 1.05rem;
  line-height: 1.75;
  color: var(--text-primary);
  margin: 0;
  white-space: pre-wrap;
  font-weight: 500;
}

/* 오꿀쌤 추천 답변 (말풍선 스타일) */
.okkul-feedback-container {
  display: flex;
  align-items: flex-start;
  gap: 16px;
  margin-top: 12px;
}

.okkul-character {
  display: flex;
  flex-direction: column;
  align-items: center;
  flex-shrink: 0;
  width: 80px;
}

.okkul-img {
  width: 60px;
  height: 60px;
  object-fit: contain;
  margin-bottom: 4px;
}

.okkul-name {
  font-size: 0.8rem;
  font-weight: 700;
  color: var(--text-secondary);
}

.speech-bubble {
  position: relative;
  background: #FFFFFF;
  border: 2px solid var(--primary-color);
  border-radius: 16px;
  padding: 20px 24px;
  flex-grow: 1;
  box-shadow: 0 2px 10px rgba(0,0,0,0.05);
}

.speech-bubble::after {
  content: '';
  position: absolute;
  top: 24px;
  left: -10px;
  width: 16px;
  height: 16px;
  background: #FFFFFF;
  border-bottom: 2px solid var(--primary-color);
  border-left: 2px solid var(--primary-color);
  transform: rotate(45deg);
  border-radius: 0 0 0 4px;
}

.bubble-title {
  font-size: 1rem;
  font-weight: 800;
  color: #8B7300;
  margin: 0 0 8px 0;
  display: flex;
  align-items: center;
  gap: 6px;
}

.bubble-text {
  font-size: 1rem;
  line-height: 1.7;
  color: #333;
  margin: 0;
  white-space: pre-wrap;
}

/* 페이지네이션 */
.pagination {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 20px;
  margin-top: 32px;
  padding-top: 24px;
  border-top: 1px solid var(--border-thin);
}

.page-btn {
  width: 40px;
  height: 40px;
  border-radius: 50%;
  border: var(--border-primary);
  background: var(--bg-secondary);
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: all 0.2s;
  color: var(--text-primary);
  box-shadow: var(--shadow-sm);
}

.page-btn:hover:not(:disabled) {
  background: var(--primary-color);
  color: #212529;
  border-color: var(--primary-color);
  transform: translateY(-2px);
  box-shadow: var(--shadow-md);
}

.page-btn:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

.page-info {
  font-size: 0.875rem;
  font-weight: 700;
  color: var(--text-secondary);
}

.analyze-btn-wrapper {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 16px;
  margin-top: 20px;
}

.recording-status {
  background: rgba(16, 185, 129, 0.1);
  padding: 8px 20px;
  border-radius: 20px;
  font-size: 0.875rem;
  font-weight: 700;
  color: #10b981;
  display: flex;
  align-items: center;
  gap: 8px;
}

.recording-status::before {
  content: "";
  display: inline-block;
  width: 8px;
  height: 8px;
  background: #10b981;
  border-radius: 50%;
  animation: pulse-green 1.5s infinite;
}

@keyframes pulse-green {
  0% { transform: scale(1); opacity: 1; }
  50% { transform: scale(1.5); opacity: 0.5; }
  100% { transform: scale(1); opacity: 1; }
}

.analyze-btn {
  min-width: 280px;
  padding: 16px 32px;
  background: var(--primary-color);
  color: #212529;
  border: none;
  border-radius: 12px;
  font-size: 1.1rem;
  font-weight: 700;
  cursor: pointer;
  transition: all 0.3s cubic-bezier(0.4, 0, 0.2, 1);
  box-shadow: var(--shadow-md);
}

.analyze-btn:hover:not(:disabled) {
  background: var(--primary-hover);
  transform: translateY(-4px);
  box-shadow: var(--shadow-lg);
}

.analyze-btn:disabled {
  background: var(--bg-tertiary);
  color: var(--text-tertiary);
  cursor: not-allowed;
  box-shadow: none;
}

/* Dark Mode Overrides */
.dark-mode .tab-btn.active {
  background: var(--primary-color);
  color: #212529;
}

.dark-mode .analyze-btn {
  background: var(--primary-color);
  color: #212529;
}

.dark-mode .report-span.highlighted {
  color: #212529;
}

.error-box {
  margin-top: 20px;
  padding: 16px;
  background-color: rgba(239, 68, 68, 0.1);
  color: #ef4444;
  border: 1px solid rgba(239, 68, 68, 0.2);
  border-radius: 12px;
  font-weight: 600;
  text-align: center;
}
</style>
