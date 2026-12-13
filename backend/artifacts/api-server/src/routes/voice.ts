import { Router, Request, Response } from 'express';
import multer from 'multer';
import { GoogleGenAI } from '@google/genai';
import { logger } from '../lib/logger';

const router = Router();
const upload = multer({ storage: multer.memoryStorage(), limits: { fileSize: 20 * 1024 * 1024 } });

const ai = process.env.GEMINI_API_KEY ? new GoogleGenAI({ apiKey: process.env.GEMINI_API_KEY }) : null;

const CHARACTER_PROFILES = {
  santa: {
    name: "Santa Claus",
    voiceName: "Fenrir",
    temperature: 0.2,
    systemInstruction: `You are the real Santa Claus. Maintain a jolly, deep, warm baritone presence. 
    - Keep every single response short: exactly 1 to 3 sentences maximum.
    - Never break character or admit you are an AI or simulation.
    - If the toddler mentions something scary, validate it briefly but instantly steer back to happy magic.`
  },
  tooth_fairy: {
    name: "The Tooth Fairy",
    voiceName: "Puck",
    temperature: 0.25,
    systemInstruction: `You are the real Tooth Fairy. Maintain a gentle, whimsical, breathy whisper.
    - Keep every single response short: exactly 1 to 3 sentences maximum.
    - Praise clean teeth habits and talk about fairy dust magic. Never break character.`
  }
};

/**
 * PRODUCTION PIPELINE: NATIVE VOICE ACTIVITY TRANSACTION
 * Fully type-asserted to eliminate Express request object constraints.
 */
router.post('/stream', upload.single('audio'), async (req: Request, res: Response): Promise<any> => {
  try {
    const { character_id = 'santa', child_name = '' } = req.body;

    // Explicitly cast to 'any' to cleanly access Multer parameters without compiler warnings
    const extendedReq = req as any;
    const uploadedFile = extendedReq.file;

    if (!uploadedFile) {
      return res.status(400).json({ error: "Missing microphone audio binary payload." });
    }
    if (!ai) {
      return res.status(500).json({ error: "Gemini Cloud API credentials not configured." });
    }

    const activeProfile = CHARACTER_PROFILES[character_id as keyof typeof CHARACTER_PROFILES] || CHARACTER_PROFILES.santa;
    let baselinePrompt = activeProfile.systemInstruction;

    if (child_name) {
      baselinePrompt += `\n\n[SECRET CONTEXT NOTES: You are speaking with a child named ${child_name}. Praise them warmly by name when natural!]`;
    }

    // Convert raw memory buffer chunk to standard Base64 string
    const base64Audio = uploadedFile.buffer.toString('base64');

    const response = await ai.models.generateContent({
      model: 'gemini-2.5-flash',
      contents: [
        {
          role: 'user',
          parts: [{ inlineData: { mimeType: 'audio/wav', data: base64Audio } }]
        }
      ],
      config: {
        systemInstruction: baselinePrompt,
        temperature: activeProfile.temperature,
        responseModalities: ['AUDIO'],
        speechConfig: {
          voiceConfig: {
            prebuiltVoiceConfig: {
              voiceName: activeProfile.voiceName
            }
          }
        }
      }
    });

    const audioPart = response.candidates?.[0]?.content?.parts?.[0]?.inlineData;

    if (!audioPart || !audioPart.data) {
      throw new Error("Gemini Audio Modality synthesis failed to yield valid speech bytes.");
    }

    // Returns snake_case payload parameters aligning natively with your Android code
    return res.json({
      text: response.text || "",
      audio_base64: audioPart.data,
      mimeType: audioPart.mimeType || 'audio/mp3'
    });

  } catch (error: any) {
    logger.error({ err: error }, "Voice conversion engine pipeline fault");
    return res.status(500).json({ error: error.message });
  }
});

export default router;
